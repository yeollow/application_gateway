package gateway.http

data class HttpRequest(
    val method: String,
    val path: String,       // request-target
    val httpVersion: String,
    val headers: MutableMap<String, String>,
    val body: String = "",
    val clientIp: String = "unknown"
) {
    fun getHeader(name: String): String? = headers[name.lowercase()]

    fun setHeader(name: String, value: String) {
        headers[name.lowercase()] = value
    }
}
