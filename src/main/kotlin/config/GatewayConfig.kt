package gateway.config

import gateway.health.HealthCheckStrategy
import gateway.health.strategy.HttpActuatorStrategy
import gateway.health.strategy.TcpStrategy

data class GatewayProperties(
    val port: Int = 9000,
    val metricsPort: Int = 9091,
    val threadPoolSize: Int = 200,
    val healthCheck: HealthCheckConfig = HealthCheckConfig(),
    val connectionPool: ConnectionPoolConfig = ConnectionPoolConfig(),
    val routes: List<RouteConfig> = emptyList()
)

data class HealthCheckConfig(
    val intervalMs: Long = 5_000,
    val unhealthyThreshold: Int = 2
)

data class ConnectionPoolConfig(
    val minPoolSize: Int = 5,
    val maxPoolSize: Int = 30,
    val borrowTimeoutMs: Long = 3_000,
    val idleTimeoutMs: Long = 30_000,
    val connectTimeoutMs: Int = 3_000,
    val evictIntervalMs: Long = 10_000,
    val maxUsagePerConnection: Int = 90
)

sealed class HealthCheckStrategyConfig {
//    tcp
    data class Tcp(
        val timeoutMs: Int = 2_000
    ) : HealthCheckStrategyConfig()

//    spring actuator
    data class HttpActuator(
        val path: String = "/actuator/health",
        val expectedStatus: String = "UP",
        val timeoutMs: Int = 3_000
    ) : HealthCheckStrategyConfig()

    fun toStrategy(): HealthCheckStrategy = when (this) {
        is Tcp -> TcpStrategy(timeoutMs)
        is HttpActuator -> HttpActuatorStrategy(path, expectedStatus, timeoutMs)
    }
}

data class RouteConfig(
    val id: String,
    val pathPattern: String,
    val prefixPath: String = "",
    val targets: List<TargetConfig>,
    val healthCheck: HealthCheckStrategyConfig = HealthCheckStrategyConfig.Tcp()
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

