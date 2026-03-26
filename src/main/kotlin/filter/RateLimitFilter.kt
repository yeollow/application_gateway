package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.ratelimit.RateLimiter
import org.slf4j.LoggerFactory

/**
 * Rate Limiting 필터
 *
 * 클라이언트 IP를 key로 Token Bucket Rate Limiter를 조회한다.
 * 한도 초과 시 429 Too Many Requests를 반환한다.
 *
 * 응답 헤더 (draft-ietf-httpapi-ratelimit-headers-10):
 *   - RateLimit-Policy: 정책 광고 (quota, window)
 *   - RateLimit: 현재 상태 (remaining, reset seconds)
 *   - Retry-After: 재시도까지 대기 시간 (초) — 429 응답 시에만
 */
class RateLimitFilter(private val rateLimiter: RateLimiter) : Filter {

    private val logger = LoggerFactory.getLogger(RateLimitFilter::class.java)

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
        val result = rateLimiter.tryAcquire(request.clientIp)

        val response = if (result.allowed) {
            chain.proceed(request)
        } else {
            logger.warn("Rate limit 초과: clientIp={}, path={}", request.clientIp, request.path)
            HttpResponse.tooManyRequests(result.resetSeconds.toInt())
        }

//        https://datatracker.ietf.org/doc/draft-ietf-httpapi-ratelimit-headers/
//              RateLimit-Policy, RateLimit
        return response.apply {
            headers["RateLimit-Policy"] = "\"default\";q=${result.limit};w=${result.windowSeconds}"
            headers["RateLimit"] = "\"default\";r=${result.remaining};t=${result.resetSeconds}"
        }
    }

}
