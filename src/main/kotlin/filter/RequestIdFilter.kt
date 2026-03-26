package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse
import java.util.UUID

/**
 * X-Request-Id 생성 필터
 *
 * 요청 추적을 위해 고유한 Request ID를 Gateway가 직접 생성한다.
 *
 * 동작:
 *   - 클라이언트가 보낸 X-Request-Id는 무시하고 항상 새로 생성
 *   - 클라이언트 값을 신뢰하면 로그 오염·추적 교란이 가능하므로 Gateway가 유일한 발급자
 *   - 요청 헤더와 응답 헤더 모두에 포함
 *
 * UUID v4 전체 사용 근거:
 *   - 128bit → 10만 동시 요청에서도 충돌 확률 사실상 0%
 *   - 8자(32bit) 대비 로그 검색 정확도 극대화
 */
class RequestIdFilter : Filter {

    companion object {
        const val HEADER_NAME = "X-Request-Id"
    }

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
        val requestId = UUID.randomUUID().toString()
        request.setHeader(HEADER_NAME, requestId)

        val response = chain.proceed(request)
        return response.apply { headers[HEADER_NAME] = requestId }
    }
}
