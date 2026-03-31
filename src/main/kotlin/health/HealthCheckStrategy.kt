package gateway.health

import gateway.config.TargetConfig

interface HealthCheckStrategy {
    fun check(target: TargetConfig): HealthCheckResult
}
