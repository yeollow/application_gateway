package gateway.http

import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * HTTP/1.1 파서 (RFC 9112)
 *
 * InputStream에서 바이트를 읽어 HttpRequest / HttpResponse 객체로 변환한다.
 * 헤더는 ASCII 텍스트로, Body는 바이트 단위로 읽어 UTF-8 변환한다.
 */
object HttpParser {

    private const val MAX_BODY_SIZE = 1024 * 1024 // 1MB
    private const val MAX_REQUEST_LINE_LENGTH = 8320 // 8KB URI + method/version 여유분 (128bytes)
    private val ALLOWED_METHODS = setOf("GET", "POST")
    private val MAX_METHOD_LENGTH = ALLOWED_METHODS.maxOf { it.length }

    fun parse(inputStream: InputStream): HttpRequest {
        val stream = BufferedInputStream(inputStream)

        //        https://datatracker.ietf.org/doc/html/rfc9112#name-request-line, URI가 너무 긴 경우 414 URI Too Long
//              구체적인 길이 제한에 대한 표준 없음. Nginx 8KB 기본값 적용
//              https://nginx.org/en/docs/http/ngx_http_core_module.html#large_client_header_buffers
//              파싱 전에 Request-Line 길이를 제한하여, 초대형 URI로 인한 메모리 낭비를 방지
        val requestLine = readLine(stream, MAX_REQUEST_LINE_LENGTH)
            ?: throw HttpParseException("빈 요청: Request-Line이 없습니다")

        val (method, path, version) = parseRequestLine(requestLine)
//        https://datatracker.ietf.org/doc/html/rfc9112#name-request-line, 구현된 method보다 긴 method는 501 Not Implemented
        if (method.length > MAX_METHOD_LENGTH) {
            throw MethodNotImplementedException("구현된 Method모다 긴 Method: $method")
        }
//        https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed, 허용되지 않는 method는 405 Method Not Allowed
        if (method !in ALLOWED_METHODS) {
            throw MethodNotAllowedException("허용되지 않는 HTTP Method: $method")
        }
        val headers = parseHeaders(stream)

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength > MAX_BODY_SIZE) {
            throw ContentTooLargeException("요청 본문 크기 초과: ${contentLength}bytes (최대: ${MAX_BODY_SIZE}bytes)")
        }
        val bodyBytes = readExactBytes(stream, contentLength)
        val body = String(bodyBytes, Charsets.UTF_8)

        return HttpRequest(
            method = method,
            path = path,
            httpVersion = version,
            headers = headers,
            body = body
        )
    }

    fun parseResponse(inputStream: InputStream): HttpResponse {
        val stream = BufferedInputStream(inputStream)

        val statusLine = readLine(stream)
            ?: throw HttpParseException("빈 응답: Status-Line이 없습니다")

        val (statusCode, reasonPhrase) = parseStatusLine(statusLine)
        val headers = parseHeaders(stream)
        val body = readResponseBody(stream, headers)

        val responseHeaders = headers.toMutableMap()
        if (responseHeaders.remove("transfer-encoding") != null) {
            responseHeaders["content-length"] = body.toByteArray(Charsets.UTF_8).size.toString()
        }

        return HttpResponse(
            statusCode = statusCode,
            reasonPhrase = reasonPhrase,
            headers = responseHeaders,
            body = body
        )
    }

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
     * Header-Fields 파싱
     * https://datatracker.ietf.org/doc/html/rfc9112#name-message-format, Message Format
     * 빈 줄(\r\n)을 만나면 종료.
     */
    private fun parseHeaders(stream: BufferedInputStream): MutableMap<String, String> {
        val headers = mutableMapOf<String, String>()

        while (true) {
            val line = readLine(stream) ?: break
            if (line.isEmpty()) break

            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                val key = line.substring(0, colonIndex).trim().lowercase()
                val value = line.substring(colonIndex + 1).trim()
                headers[key] = value
            }
        }

        return headers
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
    private fun readResponseBody(stream: BufferedInputStream, headers: Map<String, String>): String {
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
            contentLength != null && contentLength > 0 -> {
                String(readExactBytes(stream, contentLength), Charsets.UTF_8)
            }
            else -> ""
        }
    }

    /**
     * Transfer-Encoding: chunked 응답을 읽는다.
     * https://datatracker.ietf.org/doc/html/rfc9112#name-transfer-codings, Transfer Codings : chunked
     *      응답 크기를 모르는 데이터 전송을 위해, Content-Length 없이도 메시지 끝을 알 수 있음.
     * 형식: {chunk-size}\r\n{chunk-data}\r\n ... 0\r\n\r\n
     */
    private fun readChunked(stream: BufferedInputStream): String {
        val result = ByteArrayOutputStream()

        while (true) {
            val sizeLine = readLine(stream) ?: break
            val chunkSize = sizeLine.trim().toIntOrNull(16) ?: 0
            if (chunkSize == 0) break

            val chunkBytes = readExactBytes(stream, chunkSize)
            result.write(chunkBytes)
            readLine(stream) // chunk 끝의 \r\n 소비
        }

        return String(result.toByteArray(), Charsets.UTF_8)
    }

    /**
     * InputStream에서 \r\n을 구분자로 한 줄을 읽는다 (ASCII).
     */
    private fun readLine(stream: BufferedInputStream, maxLength: Int = 0): String? {
        val buffer = ByteArrayOutputStream()
        var prev = -1

        while (true) {
            val current = stream.read()
            if (current == -1) {
                return if (buffer.size() == 0) null
                else buffer.toString(Charsets.US_ASCII.name())
            }
            if (prev == '\r'.code && current == '\n'.code) {
                val bytes = buffer.toByteArray()
                return String(bytes, 0, bytes.size - 1, Charsets.US_ASCII)
            }
            buffer.write(current)
            if (maxLength > 0 && buffer.size() > maxLength) {
                throw UriTooLongException("Request-Line 길이 초과 (최대: ${maxLength}자)")
            }
            prev = current
        }
    }

    /**
     * InputStream에서 정확히 length 바이트를 읽는다.
     * Content-Length는 바이트 수이므로 바이트 단위로 읽어야 멀티바이트 문자를 올바르게 처리한다.
     * https://datatracker.ietf.org/doc/html/rfc9110#name-content-length, content-length
     */
    private fun readExactBytes(stream: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return byteArrayOf()

        val buffer = ByteArray(length)
        var totalRead = 0
        while (totalRead < length) {
            val read = stream.read(buffer, totalRead, length - totalRead)
            if (read == -1) break
            totalRead += read
        }
        return buffer.copyOf(totalRead)
    }
}
