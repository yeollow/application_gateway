package gateway

import gateway.config.ConfigLoader
import gateway.filter.FilterChain
import gateway.filter.FilterChainFactory
import gateway.filter.Filter
import gateway.http.ContentTooLargeException
import gateway.http.HttpParseException
import gateway.http.MethodNotAllowedException
import gateway.http.MethodNotImplementedException
import gateway.http.UriTooLongException
import gateway.http.HttpParser
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.http.HttpWriter
import gateway.proxy.ReverseProxy
import gateway.routing.Router
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.net.Socket

private val logger = LoggerFactory.getLogger("gateway.GatewayApplication")

fun main() {
    val properties = ConfigLoader.load()
    // path 정규식 compile
    val router = Router(properties.routes)
    // Upstream 서버 reverse proxy, 현재 Route 별 timeout은 모두 기본값
    val proxy = ReverseProxy()

    // 필터 체인
    val filters = FilterChainFactory.create(properties)
    logger.info("Filter pipeline: {}", filters.map { it::class.simpleName })

    // 클라이언트 TCP 연결 대기
    val serverSocket = ServerSocket(properties.port)
    logger.info("=== API Gateway started on port {} ===", properties.port)

    while (true) {
        // 클라이언트 연결 수락, 스레드 실행
        val clientSocket: Socket = serverSocket.accept()
        Thread {
            processRequest(clientSocket, filters) { request ->
                handleRouting(request, router, proxy)
            }
        }.start()
    }
}

// HTTP parsing -> filter chain -> upstream -> response
private fun processRequest(
    clientSocket: Socket,
    filters: List<Filter>,
    routingHandler: (HttpRequest) -> HttpResponse
) {
    clientSocket.use { socket ->
        val output = socket.getOutputStream()

        val response = runCatching {
            val clientAddr = socket.inetAddress?.hostAddress ?: "unknown"
            val request = HttpParser.parse(socket.getInputStream())
                .copy(clientIp = clientAddr)
            logger.debug(">>> Client 요청 수신: {} {} [client={}]", request.method, request.path, clientAddr)

            // 필터 체인 실행, Filter 모두 검증 후 routing handler lambda 실행
            FilterChain(filters, routingHandler)
                .proceed(request)

        }.getOrElse { e -> handleRequestError(e) }

        // upstream 응답을 클라이언트 소켓에 전송 (에러 응답 포함)
        logger.debug("<<< Upstream 응답, Client 전송: {} {}\n  {}", response.statusCode, response.reasonPhrase, response.body)
        runCatching { HttpWriter.write(output, response) }
    }
}

private fun handleRouting(
    request: HttpRequest,
    router: Router,
    proxy: ReverseProxy
): HttpResponse {
    // 요청 경로에 매칭되는 라우트 검색 (longest prefix match)
    val route = router.match(request.path)
        ?: return HttpResponse.notFound()
    // 라우트 내 LoadBalancer로 upstream target 선택 (round-robin)
    val target = route.chooseTarget()
    // upstream 서버로 요청 전달 (prefixPath 경로 변환 포함)
    return proxy.forward(request = request, prefixPath = route.prefixPath, target = target)
}

private fun handleRequestError(e: Throwable): HttpResponse = when (e) {
    is MethodNotAllowedException -> {
        logger.warn("허용되지 않는 HTTP Method: {}", e.message)
        HttpResponse.methodNotAllowed(e.message ?: "")
    }
    is MethodNotImplementedException -> {
        logger.warn("미지원 HTTP Method: {}", e.message)
        HttpResponse.notImplemented(e.message ?: "")
    }
    is UriTooLongException -> {
        logger.warn("URI 길이 초과: {}", e.message)
        HttpResponse.uriTooLong()
    }
    is ContentTooLargeException -> {
        logger.warn("요청 본문 크기 초과: {}", e.message)
        HttpResponse.contentTooLarge()
    }
    is HttpParseException -> {
        logger.warn("HTTP 파싱 실패: {}", e.message)
        HttpResponse.badRequest("""{"error":"${e.message}"}""")
    }
    else -> {
        logger.error("요청 처리 중 오류 발생", e)
        HttpResponse.internalServerError()
    }
}
