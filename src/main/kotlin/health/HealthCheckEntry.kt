package gateway.health

import gateway.config.RouteConfig

data class HealthCheckEntry(
    val config: RouteConfig,
    val healthManager: TargetHealthManager
) {
    val strategy: HealthCheckStrategy = config.healthCheck.toStrategy()
}
