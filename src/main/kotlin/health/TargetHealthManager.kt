package gateway.health

import gateway.config.TargetConfig
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class TargetHealthManager(targets: List<TargetConfig>) {
    private val logger = LoggerFactory.getLogger(TargetHealthManager::class.java)

//    daemon + request thread, N대 요청
    private val healthyTargets: MutableSet<TargetConfig> =
        Collections.synchronizedSet(targets.toMutableSet())
    private val failureCounts = ConcurrentHashMap<TargetConfig, Int>()

    fun getHealthyTargets(): List<TargetConfig> =
        synchronized(healthyTargets) { healthyTargets.toList() }

    fun markHealthy(target: TargetConfig) {
        failureCounts.remove(target)
        healthyTargets.add(target)
    }

    fun markUnhealthy(target: TargetConfig) {
        failureCounts.remove(target)
        healthyTargets.remove(target)

        logger.warn("타겟 unhealthy 전환: {}:{}", target.host, target.port)
    }

    fun isOverFailureThreshold(target: TargetConfig, threshold: Int): Boolean {
//        merge, 원자적 실행
        val count = failureCounts.merge(target, 1) { old, _ -> old + 1 } ?: 1
        return count >= threshold
    }
}
