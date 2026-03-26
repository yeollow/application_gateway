package gateway.loadbalance

import gateway.config.TargetConfig

interface LoadBalancer {
    fun choose(targets: List<TargetConfig>): TargetConfig
}
