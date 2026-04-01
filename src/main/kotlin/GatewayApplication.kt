package gateway

import gateway.config.ConfigLoader
import gateway.filter.Filter
import gateway.filter.FilterChain
import gateway.filter.FilterChainFactory
import gateway.health.HealthCheckEntry
import gateway.health.HealthChecker
import gateway.http.ContentTooLargeException
import gateway.http.HttpParseException
import gateway.http.MethodNotAllowedException
import gateway.http.MethodNotImplementedException
import gateway.http.UriTooLongException
import gateway.http.HttpParser
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.http.HttpWriter
import gateway.pool.UpstreamConnectionPool
import gateway.proxy.ReverseProxy
import gateway.routing.Router
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private val logger = LoggerFactory.getLogger("gateway.GatewayApplication")

fun main() {
    val properties = ConfigLoader.load()
    // path 정규식 compile
    val router = Router(properties.routes)
    // 커넥션 풀: upstream 소켓 재사용으로 TIME_WAIT 포트 고갈 방지
    val connectionPool = UpstreamConnectionPool(properties.connectionPool)
    val proxy = ReverseProxy(connectionPool)

    // 업스트림 헬스 체크, 등록된 Route가 어떤 HealthCheck 전략(strategy)로 어떤 매니저(healthManager)를 통해 healthy target을 가지는지.
    val healthCheckEntries = router.routes.map { route ->
        HealthCheckEntry(route.config, route.healthManager)
    }
    HealthChecker(healthCheckEntries, properties.healthCheck)

    // 필터 체인
    val filters = FilterChainFactory.create()
    logger.info("Filter pipeline: {}", filters.map { it::class.simpleName })

    // 스레드 풀: bounded queue로 백프레셔 확보 (pool + queue = 2N 동시 요청 수용)
    val poolSize = properties.threadPoolSize
    val executor = ThreadPoolExecutor(
        poolSize, poolSize,
        60L, TimeUnit.SECONDS,
        LinkedBlockingQueue(poolSize),
        ThreadPoolExecutor.AbortPolicy()
    )

    // 클라이언트 TCP 연결 대기
    val serverSocket = ServerSocket(properties.port)
    logger.info("=== Application Gateway started on port {} ===", properties.port)

    Runtime.getRuntime().addShutdownHook(Thread {
        logger.info("Application Gateway 종료 중...")
        runCatching { serverSocket.close() }
        executor.shutdown()
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            executor.shutdownNow()
        }
        connectionPool.shutdown()
    })

    while (true) {
        // 클라이언트 연결 수락
        val clientSocket: Socket = serverSocket.accept()
        val clientIp = clientSocket.inetAddress?.hostAddress ?: "unknown"

        try {
            executor.submit {
                processRequest(clientSocket, filters) { request ->
                    handleRouting(request, router, proxy)
                }
            }
        } catch (e: RejectedExecutionException) {
            logger.warn("스레드 풀 포화, 연결 거부: clientIp={}", clientIp)
            runCatching { clientSocket.close() }
        }
    }
}

// HTTP parsing -> filter chain -> upstream -> response
private fun processRequest(
    clientSocket: Socket,
    filters: List<Filter>,
    routingHandler: (HttpRequest) -> HttpResponse
) {
    clientSocket.use { socket ->
        // Slow HTTP 공격 방어: 개별 read() 호출에 3초 타임아웃 적용
        socket.soTimeout = 3000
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
    // 라우트 내 healthy 타겟에서 LoadBalancer로 upstream target 선택 (round-robin)
    val target = route.chooseTarget()
        ?: return HttpResponse.serviceUnavailable()
    // upstream 서버로 요청 전달 (prefixPath 경로 변환 포함)
    return proxy.forward(request = request, prefixPath = route.prefixPath, target = target)
}

private fun handleRequestError(e: Throwable): HttpResponse = when (e) {
    is SocketTimeoutException -> {
        logger.warn("클라이언트 읽기 타임아웃 (Slow HTTP 의심): {}", e.message)
        HttpResponse.requestTimeout()
    }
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
