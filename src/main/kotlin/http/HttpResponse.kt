package gateway.http

class HttpResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val headers: MutableMap<String, String> = mutableMapOf(),
    val body: ByteArray = EMPTY_BODY
) {
    companion object {
        private val EMPTY_BODY = ByteArray(0)

        private fun json(statusCode: Int, reasonPhrase: String, body: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val headers = mutableMapOf(
                "Content-Type" to "application/json",
                "Content-Length" to bodyBytes.size.toString(),
                "Connection" to "close"
            )
            headers.putAll(extraHeaders)
            return HttpResponse(statusCode, reasonPhrase, headers, bodyBytes)
        }

//        https://datatracker.ietf.org/doc/html/rfc9112#section-3.2, Request Target이 올바르지 않을 경우 400 에러를 발생.
        fun badRequest(message: String) = json(400, "Bad Request", message)

        fun unauthorized(message: String = """{"error":"Unauthorized","message":"Authentication required"}""") =
            json(401, "Unauthorized", message, mapOf("WWW-Authenticate" to """Bearer error="invalid_token""""))

        fun notFound() = json(404, "Not Found", """{"error":"Not Found"}""")

//        https://datatracker.ietf.org/doc/html/rfc6585#page-3, Rate Limit의 429 Too Many Requests RFC 6585
        fun tooManyRequests(retryAfter: Int = 1): HttpResponse {
            val body = """{"error":"Too Many Requests","message":"Rate limit exceeded. Please try again later."}"""
            return json(429, "Too Many Requests", body, mapOf("Retry-After" to retryAfter.toString()))
        }

        fun internalServerError(message: String = """{"error":"Internal Server Error"}""") =
            json(500, "Internal Server Error", message)

        fun badGateway(message: String = """{"error":"Bad Gateway","message":"Failed to connect to upstream server"}""") =
            json(502, "Bad Gateway", message)

        fun gatewayTimeout(message: String = """{"error":"Gateway Timeout","message":"Upstream server did not respond in time"}""") =
            json(504, "Gateway Timeout", message)

//        https://datatracker.ietf.org/doc/html/rfc9110#name-413-content-too-large, Content Too Large
        fun contentTooLarge() =
            json(413, "Content Too Large", """{"error":"Content Too Large","message":"Request body exceeds maximum allowed size"}""")

//        https://datatracker.ietf.org/doc/html/rfc9110#name-414-uri-too-long, URI Too Long
        fun uriTooLong() =
            json(414, "URI Too Long", """{"error":"URI Too Long","message":"Request URI exceeds maximum allowed length"}""")

//        https://datatracker.ietf.org/doc/html/rfc9110#name-405-method-not-allowed, Method Not Allowed
        fun methodNotAllowed(method: String) =
            json(405, "Method Not Allowed", """{"error":"Method Not Allowed","message":"HTTP method not allowed: $method"}""")

//        https://datatracker.ietf.org/doc/html/rfc9110#name-501-not-implemented, Not Implemented
        fun notImplemented(method: String) =
            json(501, "Not Implemented", """{"error":"Not Implemented","message":"HTTP method not supported: $method"}""")

//        https://datatracker.ietf.org/doc/html/rfc9110#name-408-request-timeout, Request Timeout
        fun requestTimeout() =
            json(408, "Request Timeout", """{"error":"Request Timeout","message":"Client did not send a complete request in time"}""")

//        https://datatracker.ietf.org/doc/html/rfc9110#name-503-service-unavailable, Service Unavailable
        fun serviceUnavailable() =
            json(503, "Service Unavailable", """{"error":"Service Unavailable","message":"No healthy upstream targets available"}""")
    }
}
