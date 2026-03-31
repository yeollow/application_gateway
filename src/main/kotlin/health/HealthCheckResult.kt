package gateway.health

sealed class HealthCheckResult {
    data object Healthy : HealthCheckResult()
    data class Unhealthy(val reason: String) : HealthCheckResult()
}
