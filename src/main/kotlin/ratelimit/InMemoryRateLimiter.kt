package gateway.ratelimit

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * In-Memory Token Bucket Rate Limiter
 *
 * ConcurrentHashMap으로 클라이언트 IP별 토큰 버킷을 관리한다.
 * Redis 의존 없이 단일 Gateway 인스턴스에서 동작한다.
 *
 * @param capacity 버킷 최대 토큰 수
 * @param refillRate 초당 리필 토큰 수
 */
class InMemoryRateLimiter(
    private val capacity: Int,
    private val refillRate: Int
) : RateLimiter {

    private val windowSeconds = (capacity + refillRate - 1) / refillRate
    private val buckets = ConcurrentHashMap<String, TokenBucket>()

    init {
        val cleanupExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "rate-limiter-cleanup").apply { isDaemon = true }
        }
        cleanupExecutor.scheduleAtFixedRate(::removeIdleBuckets, 5, 5, TimeUnit.MINUTES)
    }

    override fun tryAcquire(key: String): RateLimitResult {
        val bucket = buckets.computeIfAbsent(key) { TokenBucket(capacity, refillRate, windowSeconds) }
        return bucket.tryAcquire()
    }

//    5분 지나면 idle bucket, 제거.
    private fun removeIdleBuckets() {
        val now = System.nanoTime()
        val staleThresholdNanos = TimeUnit.MINUTES.toNanos(5)
        buckets.entries.removeIf { (_, bucket) ->
            now - bucket.lastAccessNanos > staleThresholdNanos
        }
    }
}
