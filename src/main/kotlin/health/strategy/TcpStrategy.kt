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
//            api gateway를 매개한 실제 upstream 요청도 socket.connect를 사용함.
//                  -> healthCheckStrategy랑 겹치면 ? -> socket port 범위를 제한 해야할 듯 ? upstream 요청을 위한 연결이랑 ?

            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), timeoutMs)
            }
            HealthCheckResult.Healthy
        }.getOrElse { e ->
            HealthCheckResult.Unhealthy("TCP 연결 실패: ${e.message ?: e::class.simpleName}")
        }
    }
}
