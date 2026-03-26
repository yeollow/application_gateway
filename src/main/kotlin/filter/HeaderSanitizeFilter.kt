package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse
import org.slf4j.LoggerFactory

/**
 * 내부 헤더 제거 필터 (Inbound)
 *
 * 클라이언트가 보낸 내부 전용 헤더를 무조건 제거한다.
 * 이 헤더들은 Gateway만이 주입할 수 있어야 하며,
 * 외부에서 주입하면 인증 우회(스푸핑)가 가능해진다.
 */
class HeaderSanitizeFilter : Filter {

    private val logger = LoggerFactory.getLogger(HeaderSanitizeFilter::class.java)

    companion object {
        private val BLOCKED_HEADERS = listOf(
            "x-user-id",
            "x-external-user-id",
            "x-gateway-secret",
            "x-request-id"
        )
    }

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
        val removed = BLOCKED_HEADERS.filter { request.headers.remove(it) != null }
        if (removed.isNotEmpty()) {
            logger.warn("내부 헤더 제거: {} (client: {})", removed, request.clientIp)
        }

        return chain.proceed(request)
    }
}
