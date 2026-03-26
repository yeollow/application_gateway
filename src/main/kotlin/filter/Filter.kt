package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse

interface Filter {
    fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse
}
