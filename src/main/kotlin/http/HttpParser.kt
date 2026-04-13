package gateway.http

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * HTTP/1.1 파서 (RFC 9112)
 *
 * InputStream에서 바이트를 읽어 HttpRequest / HttpResponse 객체로 변환한다.
 * 헤더는 ASCII 텍스트로, Body는 바이트 단위로 읽어 UTF-8 변환한다.
 */
object HttpParser {

    private const val MAX_BODY_SIZE = 1024 * 1024 // 1MB
    private const val MAX_REQUEST_LINE_LENGTH = 8320 // 8KB URI + method/version 여유분 (128bytes)
    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")
    private val MAX_METHOD_LENGTH = ALLOWED_METHODS.maxOf { it.length }
    private const val PARSE_DEADLINE_MS = 60_000L

    private const val EOF = -1
    private val CR = '\r'.code
    private val LF = '\n'.code

    fun parse(inputStream: InputStream): HttpRequest {
        val deadlineNanos = System.nanoTime() + PARSE_DEADLINE_MS * 1_000_000L
        val stream = BufferedInputStream(inputStream)

        //        https://datatracker.ietf.org/doc/html/rfc9112#name-request-line, URI가 너무 긴 경우 414 URI Too Long
//              구체적인 길이 제한에 대한 표준 없음. Nginx 8KB 기본값 적용
//              https://nginx.org/en/docs/http/ngx_http_core_module.html#large_client_header_buffers
//              파싱 전에 Request-Line 길이를 제한하여, 초대형 URI로 인한 메모리 낭비를 방지
        val requestLine = readRequestLine(stream, deadlineNanos)

        val (method, path, version) = parseRequestLine(requestLine)
//        https://datatracker.ietf.org/doc/html/rfc9112#name-request-line, 구현된 method보다 긴 method는 501 Not Implemented
        if (method.length > MAX_METHOD_LENGTH) {
            throw MethodNotImplementedException("구현된 Method모다 긴 Method: $method")
        }
//        https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed, 허용되지 않는 method는 405 Method Not Allowed
        if (method !in ALLOWED_METHODS) {
            throw MethodNotAllowedException("허용되지 않는 HTTP Method: $method")
        }
        val headers = parseRequestHeaders(stream, deadlineNanos)

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength > MAX_BODY_SIZE) {
            throw ContentTooLargeException("요청 본문 크기 초과: ${contentLength}bytes (최대: ${MAX_BODY_SIZE}bytes)")
        }
        val bodyBytes = readExactBytes(stream, contentLength, deadlineNanos)

        return HttpRequest(
            method = method,
            path = path,
            httpVersion = version,
            headers = headers,
            body = bodyBytes
        )
    }

    fun parseResponse(inputStream: InputStream): HttpResponse {
        val stream = BufferedInputStream(inputStream)

        val statusLine = readLine(stream)
            ?: throw EOFException("upstream 연결 종료: Status-Line 없음")

        val (statusCode, reasonPhrase) = parseStatusLine(statusLine)
        val headers = parseHeaders(stream)
        val body = readResponseBody(stream, headers)

        val responseHeaders = headers.toMutableMap()
        if (responseHeaders.remove("transfer-encoding") != null) {
            responseHeaders["content-length"] = body.size.toString()
        }

        return HttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhrase,
            headers = responseHeaders,
            body = body
        )
    }

    /**
     * Request-Line을 읽는다.
     *
     * Request-Line 이전 빈 줄 처리 (RFC 9112 Section 2.2):
     *   - 빈 줄 1줄까지 무시 (일부 클라이언트의 불필요한 CRLF 허용)
     *   - 빈 줄 2줄 이상 → 400
     * Request-Line이 없으면 → 400
     */
    private fun readRequestLine(stream: BufferedInputStream, deadlineNanos: Long): String {
//        요청 시작 전 타임아웃은 Idle 연결(Chrome preconnect 등)로 간주 — Slow HTTP와 분리
        val line = try {
            readLineOrThrow(stream, MAX_REQUEST_LINE_LENGTH, deadlineNanos)
        } catch (e: SocketTimeoutException) {
            throw IdleConnectionException()
        }

//        첫 줄이 비어있지 않으면 그대로 Request-Line
        if (line.isNotEmpty()) return line

//        빈 줄 1회는 허용 (RFC 9112 Section 2.2, HTTP/1.0 호환)
        return readLineOrThrow(stream, MAX_REQUEST_LINE_LENGTH, deadlineNanos)
            .takeIf { it.isNotEmpty() }
            ?: throw HttpParseException("Request-Line 이전 빈 줄이 2줄 이상입니다")
    }

    private fun readLineOrThrow(stream: BufferedInputStream, maxLength: Int = 0, deadlineNanos: Long = 0): String =
        readLine(stream, maxLength, deadlineNanos) ?: throw HttpParseException("빈 요청: Request-Line이 없습니다")

    /**
     * Request-Line 파싱
     * https://datatracker.ietf.org/doc/html/rfc9112#name-request-line, HTTP/1.1 Message
     * Method Request-Target HTTP-Version
     *  "GET /users/1 HTTP/1.1" → Triple("GET", "/users/1", "HTTP/1.1")
     */
    private fun parseRequestLine(line: String): Triple<String, String, String> {
        val parts = line.split(" ")
        if (parts.size != 3) {
            throw HttpParseException("잘못된 Request-Line: $line")
        }
        return Triple(parts[0], parts[1], parts[2])
    }

    /**
     * 요청 Header-Fields 파싱
     *
     * 검증: Host 누락/중복 → 400
     */
    private fun parseRequestHeaders(stream: BufferedInputStream, deadlineNanos: Long): MutableMap<String, String> =
        parseHeaders(stream, deadlineNanos)
            .takeIf { "host" in it }
            ?: throw HttpParseException("Host 헤더가 누락되었습니다.")


    /**
     * Header-Fields 파싱 (요청/응답 공통)
     * https://datatracker.ietf.org/doc/html/rfc9112#name-field-syntax
     *
     * 빈 줄(CRLF)을 만나면 헤더 섹션 종료.
     */
    private fun parseHeaders(stream: BufferedInputStream, deadlineNanos: Long = 0): MutableMap<String, String> {
        val headers = mutableMapOf<String, String>()

        while (true) {
            val line = readLine(stream, deadlineNanos = deadlineNanos) ?: break
            if (line.isEmpty()) break

            val (key, value) = parseHeaderField(line)

//            Host 헤더 중복 검증 — 즉시 거부 (RFC 9112 Section 3.2)
            if (key == "host" && key in headers) {
                throw HttpParseException("Host 헤더가 2개 이상입니다")
            }
//            동일 헤더
            headers[key] = value
        }

        return headers
    }

    /**
     * 단일 헤더 줄을 파싱한다.
     *
     * 형식: field-name ":" OWS field-value OWS
     * 검증:
     *   - obs-fold (줄이 SP/HTAB으로 시작) → 400
     *   - field-name과 ":" 사이 공백 → 400
     *   - 콜론 없음 → 400
     */
    private fun parseHeaderField(line: String): Pair<String, String> {
//        obs-fold: HTTP/1.0 줄 접기 문법 — 폐기됨, Request Smuggling 벡터
        if (line[0] == ' ' || line[0] == '\t') {
            throw HttpParseException("obs-fold (줄 접기)는 허용되지 않습니다")
        }

        val colonIndex = line.indexOf(':')
        if (colonIndex <= 0) {
            throw HttpParseException("잘못된 헤더 형식: $line")
        }

//        "Content-Type : value" → field-name 뒤 공백은 허용하지 않음
        val fieldName = line.substring(0, colonIndex)
        if (fieldName.endsWith(' ') || fieldName.endsWith('\t')) {
            throw HttpParseException("헤더 field-name과 ':' 사이에 공백이 있습니다: $line")
        }

        val key = fieldName.lowercase()
        val value = line.substring(colonIndex + 1).trim()
        return key to value
    }

    /**
     * Status-Line 파싱
     * https://datatracker.ietf.org/doc/html/rfc9112#section-4, Status Line
     * "HTTP/1.1 200 OK" → Pair(200, "OK")
     */
    private fun parseStatusLine(line: String): Pair<Int, String> {
        val firstSpace = line.indexOf(' ')
        if (firstSpace < 0) throw HttpParseException("잘못된 Status-Line: $line")

        val afterVersion = line.substring(firstSpace + 1)
        val secondSpace = afterVersion.indexOf(' ')
        if (secondSpace < 0) throw HttpParseException("잘못된 Status-Line: $line")

        val statusCode = afterVersion.substring(0, secondSpace).toIntOrNull()
            ?: throw HttpParseException("잘못된 상태 코드: $line")
        val reasonPhrase = afterVersion.substring(secondSpace + 1)

        return Pair(statusCode, reasonPhrase)
    }

    /**
     * 응답 Body를 읽는다.
     * https://datatracker.ietf.org/doc/html/rfc9112#name-message-body, Message Body
     *
     */
    private fun readResponseBody(stream: BufferedInputStream, headers: Map<String, String>): ByteArray {
//        https://www.rfc-editor.org/rfc/rfc9112#name-transfer-encoding, Content-Length와 Transfer-Encoding이 모두 포함된 요청은 거부하거나 Transfer-Encoding만을 기준으로 처리.
        /*
        // 본문 내용
        A server MAY reject a request that contains both Content-Length and Transfer-Encoding or process such a request in accordance with the Transfer-Encoding alone.
        Regardless, the server MUST close the connection after responding to such a request to avoid the potential attacks.
         */
        val contentLength = headers["content-length"]?.toIntOrNull()
        val transferEncoding = headers["transfer-encoding"]

        return when {
            transferEncoding?.lowercase() == "chunked" -> readChunked(stream)
            contentLength != null && contentLength > 0 -> readExactBytes(stream, contentLength)
            else -> ByteArray(0)
        }
    }

    /**
     * Transfer-Encoding: chunked 응답을 읽는다.
     * https://datatracker.ietf.org/doc/html/rfc9112#name-transfer-codings, Transfer Codings : chunked
     *      응답 크기를 모르는 데이터 전송을 위해, Content-Length 없이도 메시지 끝을 알 수 있음.
     * 형식: {chunk-size}\r\n{chunk-data}\r\n ... 0\r\n\r\n
     */
    private fun readChunked(stream: BufferedInputStream): ByteArray {
        val result = ByteArrayOutputStream()

        while (true) {
            val sizeLine = readLine(stream) ?: break
            val chunkSize = sizeLine.trim().toIntOrNull(16) ?: 0
            if (chunkSize == 0) break

            val chunkBytes = readExactBytes(stream, chunkSize)
            result.write(chunkBytes)
            readLine(stream) // chunk 끝의 \r\n 소비
        }

        return result.toByteArray()
    }

    /**
     * InputStream에서 한 줄을 바이트 레벨로 읽는다.
     *
     * 개행 처리 (RFC 9112):
     *   - CRLF (\r\n): 표준 개행
     *   - LF 단독 (\n): 허용 — CRLF와 동일하게 줄 구분자로 처리
     *   - CR 단독 (\r 뒤에 \n이 아닌 바이트): 허용하지 않음 → 400
     */
    private fun checkDeadline(deadlineNanos: Long) {
        if (deadlineNanos > 0 && System.nanoTime() > deadlineNanos) {
            throw SocketTimeoutException("HTTP 파싱 전체 시간 초과")
        }
    }

    private fun readLine(stream: BufferedInputStream, maxLength: Int = 0, deadlineNanos: Long = 0): String? {
        val buffer = ByteArrayOutputStream()

        while (true) {
            checkDeadline(deadlineNanos)
            val byte = stream.read()

            when (byte) {
                EOF -> return buffer.toAsciiString()
                    .takeIf { it.isNotEmpty() }

                LF -> return buffer.toAsciiString()
                CR -> {
                    if (stream.read() != LF)
                        throw HttpParseException("Bare CR은 허용되지 않습니다")

                    return buffer.toAsciiString()
                }

                else -> {
                    buffer.write(byte)
                    if (maxLength > 0 && buffer.size() > maxLength)
                        throw UriTooLongException("줄 길이 초과 (최대: ${maxLength}바이트)")
                }
            }
        }
    }

    //    A recipient MUST parse an HTTP message as a sequence of octets in an encoding that is a superset of US-ASCII (RFC 9112 Message Parsing section, 2.2)
    private fun ByteArrayOutputStream.toAsciiString(): String =
        String(this.toByteArray(), Charsets.US_ASCII)

    /**
     * InputStream에서 정확히 length 바이트를 읽는다.
     * Content-Length는 바이트 수이므로 바이트 단위로 읽어야 멀티바이트 문자를 올바르게 처리한다.
     * https://datatracker.ietf.org/doc/html/rfc9110#name-content-length, content-length
     */
    private fun readExactBytes(stream: BufferedInputStream, length: Int, deadlineNanos: Long = 0): ByteArray {
        if (length <= 0) return byteArrayOf()

        val buffer = ByteArray(length)
        var totalRead = 0
        while (totalRead < length) {
            checkDeadline(deadlineNanos)
            val read = stream.read(buffer, totalRead, length - totalRead)
            if (read == -1) break
            totalRead += read
        }
        return buffer.copyOf(totalRead)
    }
}
