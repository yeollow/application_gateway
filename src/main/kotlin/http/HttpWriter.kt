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

    //    HTTP 요청 직렬화 (업스트림 전송용)
    fun writeRequest(outputStream: OutputStream, request: HttpRequest) = writeMessage(
        outputStream,
        startLine = "${request.method} ${request.path} ${request.httpVersion}",
        headers = request.headers,
        body = request.body
    )

    /**
     * HTTP 메시지 공통 직렬화 (RFC 9112 Message Format)
     *
     * start-line CRLF
     * *( field-name ":" OWS field-value OWS CRLF )
     * CRLF
     * [ message-body ]
     */
    private fun writeMessage(
        outputStream: OutputStream,
        startLine: String,
        headers: Map<String, String>,
        body: String
    ) {
        val sb = StringBuilder()

        sb.append(startLine).append(CRLF)
        headers.forEach { (key, value) -> sb.append("$key: $value$CRLF") }
        sb.append(CRLF)
        sb.append(body)

        outputStream.write(sb.toString().toByteArray(Charsets.UTF_8))
        outputStream.flush()
    }
}
