package gateway.pool

import gateway.config.TargetConfig

interface ConnectionPoolListener {
    fun onCreated(target: TargetConfig)
    fun onClosed(target: TargetConfig)
    fun onAcquireTimeout(target: TargetConfig)
}
