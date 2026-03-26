package gateway.ratelimit

interface RateLimiter {
    fun tryAcquire(key: String): RateLimitResult
}

data class RateLimitResult(
    val allowed: Boolean,   // 다음 필터 or 429
//    RateLimit header
    val remaining: Int,     // r parameter, 남은 토큰 수
    val resetSeconds: Long,  // t parameter, Retry-After
//    RateLimit-Policy header
    val limit: Int,         // q parameter, 버킷 최대 용량
    val windowSeconds: Int // w parameter, 정책 윈도우 크기
)
