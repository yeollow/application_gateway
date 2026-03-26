package gateway.loadbalance

import gateway.config.TargetConfig
import java.util.concurrent.atomic.AtomicInteger

class RoundRobinBalancer : LoadBalancer {
    private val counter = AtomicInteger(0)

    override fun choose(targets: List<TargetConfig>): TargetConfig {
        val index = (counter.getAndIncrement() and Int.MAX_VALUE) % targets.size
        return targets[index]
    }
}
