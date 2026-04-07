package gateway.metrics

import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.GaugeWithCallback
import io.prometheus.metrics.core.metrics.Histogram
import gateway.config.TargetConfig
import gateway.pool.ConnectionPoolListener
import gateway.pool.UpstreamConnectionPool
import gateway.routing.Route
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics
import java.util.concurrent.ThreadPoolExecutor

object GatewayMetrics {

    fun initialize(
        executor: ThreadPoolExecutor,
        connectionPool: UpstreamConnectionPool,
        routes: List<Route>
    ) {
        JvmMetrics.builder().register()
        registerThreadPoolMetrics(executor)
        registerConnectionPoolMetrics(connectionPool)
        registerHealthMetrics(routes)
    }

    // ── Thread Pool ──

    private fun registerThreadPoolMetrics(executor: ThreadPoolExecutor) {
        GaugeWithCallback.builder()
            .name("gateway_thread_pool_active")
            .help("현재 작업 중인 스레드 수")
            .callback { cb -> cb.call(executor.activeCount.toDouble()) }
            .register()

        GaugeWithCallback.builder()
            .name("gateway_thread_pool_idle")
            .help("유휴 스레드 수")
            .callback { cb -> cb.call((executor.poolSize - executor.activeCount).toDouble()) }
            .register()

        GaugeWithCallback.builder()
            .name("gateway_thread_pool_queue_size")
            .help("큐 대기 작업 수")
            .callback { cb -> cb.call(executor.queue.size.toDouble()) }
            .register()
    }

    val threadPoolRejectedTotal: Counter = Counter.builder()
        .name("gateway_thread_pool_rejected_total")
        .help("거부된 작업 수")
        .register()

    // ── Connection Pool ──

    private fun registerConnectionPoolMetrics(connectionPool: UpstreamConnectionPool) {
        val pools = connectionPool.pools
        val semaphores = connectionPool.semaphores
        val maxPoolSize = connectionPool.maxPoolSize

        GaugeWithCallback.builder()
            .name("gateway_connection_pool_active")
            .help("할당 중인 연결 수")
            .labelNames("target")
            .callback { cb ->
                semaphores.forEach { (target, semaphore) ->
                    cb.call(
                        (maxPoolSize - semaphore.availablePermits()).toDouble(),
                        "${target.host}:${target.port}"
                    )
                }
            }
            .register()

        GaugeWithCallback.builder()
            .name("gateway_connection_pool_idle")
            .help("유휴 연결 수")
            .labelNames("target")
            .callback { cb ->
                pools.forEach { (target, deque) ->
                    cb.call(deque.size.toDouble(), "${target.host}:${target.port}")
                }
            }
            .register()

        GaugeWithCallback.builder()
            .name("gateway_connection_pool_semaphore_available")
            .help("Semaphore 잔여 permit 수")
            .labelNames("target")
            .callback { cb ->
                semaphores.forEach { (target, semaphore) ->
                    cb.call(semaphore.availablePermits().toDouble(), "${target.host}:${target.port}")
                }
            }
            .register()
    }

    fun createConnectionPoolListener(): ConnectionPoolListener = object : ConnectionPoolListener {
        override fun onCreated(target: TargetConfig) {
            connectionPoolOpenedTotal.labelValues("${target.host}:${target.port}").inc()
        }

        override fun onClosed(target: TargetConfig) {
            connectionPoolClosedTotal.labelValues("${target.host}:${target.port}").inc()
        }

        override fun onAcquireTimeout(target: TargetConfig) {
            connectionPoolAcquireTimeoutTotal.labelValues("${target.host}:${target.port}").inc()
        }
    }

    private val connectionPoolAcquireTimeoutTotal: Counter = Counter.builder()
        .name("gateway_connection_pool_acquire_timeout_total")
        .help("Semaphore permit 획득 타임아웃 횟수")
        .labelNames("target")
        .register()

    private val connectionPoolOpenedTotal: Counter = Counter.builder()
        .name("gateway_connection_pool_opened_total")
        .help("새로 생성된 연결 수")
        .labelNames("target")
        .register()

    private val connectionPoolClosedTotal: Counter = Counter.builder()
        .name("gateway_connection_pool_closed_total")
        .help("닫힌 연결 수")
        .labelNames("target")
        .register()

    // ── 요청 처리 ──

    val requestsTotal: Counter = Counter.builder()
        .name("gateway_requests_total")
        .help("총 요청 수")
        .labelNames("status", "method", "route")
        .register()

    val requestDuration: Histogram = Histogram.builder()
        .name("gateway_request_duration_seconds")
        .help("E2E 요청 처리 시간")
        .register()

    val upstreamDuration: Histogram = Histogram.builder()
        .name("gateway_upstream_duration_seconds")
        .help("upstream 응답 시간")
        .labelNames("route", "target")
        .register()

    val failoverTotal: Counter = Counter.builder()
        .name("gateway_failover_total")
        .help("failover 발생 횟수")
        .labelNames("route")
        .register()

    // ── Health Check ──

    private fun registerHealthMetrics(routes: List<Route>) {
        GaugeWithCallback.builder()
            .name("gateway_upstream_healthy")
            .help("target 상태 (1=healthy, 0=unhealthy)")
            .labelNames("route", "target")
            .callback { cb ->
                routes.forEach { route ->
                    val healthyTargets = route.healthManager.getHealthyTargets()
                    route.targets.forEach { target ->
                        cb.call(
                            if (target in healthyTargets) 1.0 else 0.0,
                            route.id,
                            "${target.host}:${target.port}"
                        )
                    }
                }
            }
            .register()
    }
}
