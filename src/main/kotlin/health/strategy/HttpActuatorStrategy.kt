package gateway.health.strategy

import gateway.config.TargetConfig
import gateway.health.HealthCheckResult
import gateway.health.HealthCheckStrategy

class HttpActuatorStrategy(
    private val path: String = "/actuator/health",
    private val expectedStatus: String = "UP",
    private val timeoutMs: Int = 3_000
) : HealthCheckStrategy {
    override fun check(target: TargetConfig): HealthCheckResult {
        TODO("Spring Actuator HTTP 헬스 체크 구현")
    }
}
