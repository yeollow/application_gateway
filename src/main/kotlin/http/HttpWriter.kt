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

    fun write(outputStream: OutputStream, response: HttpResponse) {
        val stringBuilder = StringBuilder()

        stringBuilder.append("HTTP/1.1 ${response.statusCode} ${response.reasonPhrase}$CRLF")
        response.headers.forEach { (key, value) ->
            stringBuilder.append("$key: $value$CRLF")
        }
        stringBuilder.append(CRLF)
        stringBuilder.append(response.body)

        outputStream.write(stringBuilder.toString().toByteArray(Charsets.UTF_8))
        outputStream.flush()
    }
}
