package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse

class FilterChain(
    private val filters: List<Filter>,
    private val routingHandler: (HttpRequest) -> HttpResponse
) {
    private var index = 0

//    Filter 실행 로직, 각 Filter가 proceed를 호출.
//      모든 filter 실행 시 routing 동작 lambda 진행
    fun proceed(request: HttpRequest): HttpResponse {
        val filter = filters.getOrNull(index++)
            ?: return routingHandler(request)

        return filter.doFilter(request, this)
    }
}
