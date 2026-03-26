package gateway.ratelimit

import kotlin.math.ceil

/**
 * Token Bucket — Lazy Refill 방식의 토큰 버킷
 *
 * 요청 시점에 경과 시간을 기반으로 토큰을 리필한다 (타이머 불필요).
 * synchronized로 원자성을 보장한다.
 *
 * @param capacity 버킷 최대 토큰 수
 * @param refillRate 초당 리필 토큰 수
 * @param windowSeconds 정책 윈도우 크기 (초)
 */
class TokenBucket(
    private val capacity: Int,
    private val refillRate: Int,
    private val windowSeconds: Int
) {
    private var tokens: Double = capacity.toDouble()
    private var lastRefillNanos: Long = System.nanoTime()

//    idleBucket 제거를 위한 access time. acquire과 removeBucket이 별도의 thread에서 동작하므로 메인 메모리에 즉시 반영.
    @Volatile
    var lastAccessNanos: Long = System.nanoTime()
        private set

    @Synchronized
    fun tryAcquire(): RateLimitResult {
        refill()
        lastAccessNanos = System.nanoTime()

        val allowed = tokens >= 1.0
        if (allowed) tokens -= 1.0

        val resetSeconds = if (allowed) 0L else ceil((1.0 - tokens) / refillRate).toLong()

        return RateLimitResult(
            allowed = allowed,
            remaining = if (allowed) tokens.toInt() else 0,
            limit = capacity,
            windowSeconds = windowSeconds,
            resetSeconds = resetSeconds
        )
    }

//    가장 최신 refill 시간과 현재 시간에 따른 token 리필 갱신. (최대 capacity개)
    private fun refill() {
        val now = System.nanoTime()
        val elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0
        val newTokens = elapsedSeconds * refillRate

        if (newTokens > 0) {
            tokens = minOf(capacity.toDouble(), tokens + newTokens)
            lastRefillNanos = now
        }
    }
}
