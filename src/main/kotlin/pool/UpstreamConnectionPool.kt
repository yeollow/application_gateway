package gateway.pool

import gateway.config.ConnectionPoolConfig
import gateway.config.TargetConfig
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class UpstreamConnectionPool(
    private val config: ConnectionPoolConfig
) {
    private val logger = LoggerFactory.getLogger(UpstreamConnectionPool::class.java)

    private val pools = ConcurrentHashMap<TargetConfig, LinkedBlockingDeque<Connection>>()
    private val semaphores = ConcurrentHashMap<TargetConfig, Semaphore>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pool-evictor").apply { isDaemon = true }
    }

    init {
        scheduler.scheduleAtFixedRate(
            ::evictExpired, config.evictIntervalMs, config.evictIntervalMs, TimeUnit.MILLISECONDS
        )
        logger.info(
            "UpstreamConnectionPool 시작: maxPoolSize={}, idleTimeout={}ms, evictInterval={}ms",
            config.maxPoolSize,
            config.idleTimeoutMs,
            config.evictIntervalMs
        )
    }

    fun <T> useConnection(target: TargetConfig, retries: Int = 1, action: (Connection) -> T): T {
        val connection = borrow(target)

        return runCatching { action(connection) }
            .onSuccess { release(target, connection) }
            .getOrElse { exception ->
                invalidate(target, connection)
                if (isRetryable(exception) && retries > 0) {
                    useConnection(target, retries - 1, action).also {
                        logger.debug("커넥션 오류, 재시도: {}:{} — {}", target.host, target.port, exception.message)
                    }
                } else {
                    throw exception
                }
            }
    }

    private fun isRetryable(exception: Throwable): Boolean =
        exception is IOException && exception !is SocketTimeoutException

    private fun semaphoreFor(target: TargetConfig): Semaphore =
        semaphores.computeIfAbsent(target) { Semaphore(config.maxPoolSize) }

    private fun borrow(target: TargetConfig): Connection {
        // target 별 동시 connection 상한 Semaphore 제어, timeout 시점 까지 대기 후 connection 획득 시도
        acquirePermit(target)

        return runCatching { borrowFromPool(target) }.onFailure { semaphoreFor(target).release() }.getOrThrow()
    }

    private fun acquirePermit(target: TargetConfig) =
        semaphoreFor(target).tryAcquire(config.borrowTimeoutMs, TimeUnit.MILLISECONDS) || throw ConnectionPoolException(
            "target=${target.host}:${target.port}, maxPoolSize=${config.maxPoolSize}"
        )

    private fun poolFor(target: TargetConfig): LinkedBlockingDeque<Connection> =
        pools.computeIfAbsent(target) { LinkedBlockingDeque(config.maxPoolSize) }

    private fun borrowFromPool(target: TargetConfig): Connection =
        findReusableConnection(target) ?: createConnection(target)

    private fun findReusableConnection(target: TargetConfig): Connection? {
        val deque = poolFor(target)

        generateSequence { deque.pollFirst() }.forEach { connection ->
            if (connection.isAlive() && !connection.isIdleExpired(config.idleTimeoutMs)) {
                logger.debug("커넥션 재사용: {}:{}", target.host, target.port)
                return connection
            }
            connection.close()
        }

        return null
    }

    private fun createConnection(target: TargetConfig): Connection {
        val socket = Socket().apply {
            connect(InetSocketAddress(target.host, target.port), config.connectTimeoutMs)
        }.also {
            logger.debug("새 커넥션 생성: {}:{}", target.host, target.port)
        }

        return Connection(socket = socket)
    }

    private fun release(target: TargetConfig, connection: Connection) =
        withPermit(target) { connection.releaseToPool(target) }

    private fun invalidate(target: TargetConfig, connection: Connection) =
        withPermit(target) { connection.close() }

    //    반드시 Semaphore 접근 permit을 반환을 보장하는 inline 고차 함수
//         - lambda를 parameter로 받아 자주 호출되는 경로에 작성하여 불필요한 람다 객체 생성을 제거
//          release / invalidate는 connection 처리에만 집중
    private inline fun withPermit(target: TargetConfig, action: () -> Unit) {
        try {
            action()
        } finally {
            semaphoreFor(target).release()
        }
    }

    private fun Connection.releaseToPool(target: TargetConfig) = when {
        !isAlive() -> close()
        !poolFor(target).offerFirst(this.apply { markLastUsed() }) -> {
            logger.debug("풀 용량 초과, 커넥션 폐기: {}:{}", target.host, target.port)
            close()
        }

        else -> Unit
    }

    //    모든 target 별 connection pool에서 idle 상태로 timeout 이상 대기했거나 살아있지 않는 connection을 모두 제거
    private fun evictExpired() {
        pools.forEach { (target, deque) ->
            val removable = deque.size - config.minPoolSize
            if (removable <= 0) return@forEach

            deque.filter { it.isIdleExpired(config.idleTimeoutMs) || !it.isAlive() }
                .take(removable)
                .forEach { connection ->
                    deque.remove(connection).also {
                        logger.debug("유휴 커넥션 제거: {}:{}", target.host, target.port)
                    }
                    connection.close()
                }
        }
    }

    fun shutdown() = pools.forEach { (target, deque) ->
        generateSequence { deque.pollFirst() }
            .onEach { it.close() }
            .count()
            .also { count ->
                logger.info("커넥션 풀 종료: {}:{} ({}개 연결 닫음)", target.host, target.port, count)
            }
    }

}
