package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse

/**
 * Gateway Secret 주입 필터
 *
 * Upstream으로 전달되는 모든 요청에 X-Gateway-Secret 헤더를 주입한다.
 * App Server는 이 헤더를 확인하여 Gateway를 경유한 요청만 수락한다.
 *
 * Bypass 방지 체인:
 *   ① HeaderSanitizeFilter: 클라이언트가 보낸 X-Gateway-Secret 제거
 *   ② (중간 필터들)
 *   ③ GatewaySecretFilter: 올바른 시크릿 값으로 재주입
 */
class GatewaySecretFilter(private val secret: String) : Filter {

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
        if (secret.isNotEmpty()) {
            request.setHeader("X-Gateway-Secret", secret)
        }
        return chain.proceed(request)
    }
}
