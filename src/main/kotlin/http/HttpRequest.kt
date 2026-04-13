package gateway.http

data class HttpRequest(
    val method: String,
    var path: String,       // request-target
    val httpVersion: String,
    val headers: MutableMap<String, String>,
    val body: ByteArray = ByteArray(0),
    val clientIp: String = "unknown"
) {
    fun getHeader(name: String): String? = headers[name.lowercase()]

    fun setHeader(name: String, value: String) {
        headers[name.lowercase()] = value
    }
}
