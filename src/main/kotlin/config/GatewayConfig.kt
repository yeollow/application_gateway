package gateway.config

data class GatewayProperties(
    val port: Int = 9000,
    val rateLimiter: RateLimiterConfig = RateLimiterConfig(),
    val routes: List<RouteConfig> = emptyList()
)

data class RouteConfig(
    val id: String,
    val pathPattern: String,
    val prefixPath: String = "",
    val targets: List<TargetConfig>
)

data class RateLimiterConfig(
    val requestsPerSecond: Int = 10,
    val bucketSize: Int = 20
)

data class TargetConfig(
    val host: String = "localhost",
    val port: Int = 8080
) {
    companion object {
        fun parse(address: String): TargetConfig {
            val parts = address.split(":")
            return TargetConfig(
                host = parts[0],
                port = parts.getOrNull(1)?.toIntOrNull() ?: 8080
            )
        }
    }
}
