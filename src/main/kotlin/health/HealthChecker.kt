package gateway.health

import gateway.config.HealthCheckConfig
import gateway.config.TargetConfig
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class HealthChecker(
    private val entries: List<HealthCheckEntry>,
    private val config: HealthCheckConfig
) {
    private val logger = LoggerFactory.getLogger(HealthChecker::class.java)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "health-checker").apply { isDaemon = true }
    }

    init {
        scheduler.scheduleAtFixedRate(::checkAll, 0, config.intervalMs, TimeUnit.MILLISECONDS)
        logger.info("HealthChecker 시작: interval={}ms, threshold={}", config.intervalMs, config.unhealthyThreshold)
    }

    fun shutdown() {
        scheduler.shutdown()
        if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
            scheduler.shutdownNow()
        }
        logger.info("HealthChecker 종료")
    }

    private fun checkAll() {
        runCatching {
            entries.forEach { entry ->
                entry.config.targets.forEach { target ->
                    when (entry.strategy.check(target)) {
                        is HealthCheckResult.Healthy -> entry.healthManager.markHealthy(target)
                        is HealthCheckResult.Unhealthy -> handleUnhealthy(entry, target)
                    }
                }
            }
        }.onFailure { e -> logger.error("헬스 체크 주기 실행 중 오류", e) }
    }

    private fun handleUnhealthy(entry: HealthCheckEntry, target: TargetConfig) {
        if (!entry.healthManager.isOverFailureThreshold(target, config.unhealthyThreshold)) return

        entry.healthManager.markUnhealthy(target)
    }
}
