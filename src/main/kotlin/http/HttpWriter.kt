package gateway.http

import java.io.OutputStream

// https://datatracker.ietf.org/doc/html/rfc9112#name-message-format, HTTP Message Format (RFC 9112)
/*
    HTTP/1.1 200 OK\r\n
    Content-Type: application/json\r\n
    Content-Length: 27\r\n
    \r\n
    {"message":"Hello Gateway"}
*/
object HttpWriter {

    private const val CRLF = "\r\n"

    //    HTTP 응답 직렬화 — reason-phrase가 비어도 status-code 뒤 SP는 필수 (RFC 9112 Section 4)
    fun write(outputStream: OutputStream, response: HttpResponse) = writeMessage(
        outputStream,
        startLine = "HTTP/1.1 ${response.statusCode} ${response.reasonPhrase}",
        headers = response.headers,
        body = response.body
    )

    fun writeRequest(outputStream: OutputStream, request: HttpRequest) = writeMessage(
        outputStream,
        startLine = "${request.method} ${request.path} ${request.httpVersion}",
        headers = request.headers,
        body = request.body
    )

    /**
     * HTTP 메시지 공통 직렬화 (RFC 9112 Message Format)
     *
     * 헤더는 US-ASCII 범위 텍스트로, 바디는 원본 바이트를 그대로 쓴다.
     * gzip 등 바이너리 본문의 손실 없는 전달을 위해 바디는 인코딩 변환하지 않는다.
     */
    private fun writeMessage(
        outputStream: OutputStream,
        startLine: String,
        headers: Map<String, String>,
        body: ByteArray
    ) {
        val head = StringBuilder()
        head.append(startLine).append(CRLF)
        headers.forEach { (key, value) -> head.append(key).append(": ").append(value).append(CRLF) }
        head.append(CRLF)

        outputStream.write(head.toString().toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) outputStream.write(body)
        outputStream.flush()
    }
}
