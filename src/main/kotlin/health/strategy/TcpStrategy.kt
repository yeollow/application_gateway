package gateway.health.strategy

import gateway.config.TargetConfig
import gateway.health.HealthCheckResult
import gateway.health.HealthCheckStrategy
import java.net.InetSocketAddress
import java.net.Socket

class TcpStrategy(
    private val timeoutMs: Int = 1_000
) : HealthCheckStrategy {

    override fun check(target: TargetConfig): HealthCheckResult {
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), timeoutMs)
            }
            HealthCheckResult.Healthy
        }.getOrElse { e ->
            HealthCheckResult.Unhealthy("TCP 연결 실패: ${e.message ?: e::class.simpleName}")
        }
    }
}
