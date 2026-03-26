package gateway.config

data class GatewayProperties(
    val port: Int = 9000,
    val secret: String = "gateway-secret",
    val jwt: JwtConfig = JwtConfig(),
    val rateLimiter: RateLimiterConfig = RateLimiterConfig(),
    val redis: RedisConfig = RedisConfig(),
    val routes: List<RouteConfig> = emptyList()
)

data class RouteConfig(
    val id: String,
    val pathPattern: String,
    val prefixPath: String = "",
    val targets: List<TargetConfig>
)

data class JwtConfig(
    val secret: String = "your-secret-key-change-in-production-make-it-long-and-secure",
    val algorithm: String = "HS256",
    val publicPaths: List<String> = listOf(
        "/auth/guest",
        "/auth/kakao",
        "/auth/kakao/simple",
        "/auth/refresh",
        "/system/*"
    )
)

data class RateLimiterConfig(
    val requestsPerSecond: Int = 10,
    val bucketSize: Int = 20
)

data class RedisConfig(
    val host: String = "localhost",
    val port: Int = 6379,
    val connectTimeoutMs: Int = 1000,
    val readTimeoutMs: Int = 1000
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
