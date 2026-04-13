package gateway

import gateway.config.GatewayProperties
import gateway.filter.Filter
import gateway.filter.FilterChain
import gateway.filter.FilterChainFactory
import gateway.health.HealthCheckEntry
import gateway.health.HealthChecker
import gateway.http.ContentTooLargeException
import gateway.http.HttpParseException
import gateway.http.IdleConnectionException
import gateway.http.MethodNotAllowedException
import gateway.http.MethodNotImplementedException
import gateway.http.UriTooLongException
import gateway.http.HttpParser
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.http.HttpWriter
import gateway.metrics.GatewayMetrics
import gateway.pool.UpstreamConnectionPool
import gateway.proxy.ReverseProxy
import gateway.routing.Router
import io.prometheus.metrics.exporter.httpserver.HTTPServer
import org.slf4j.LoggerFactory
import gateway.proxy.UpstreamUnreachableException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class GatewayServer(private val properties: GatewayProperties) {

    private val logger = LoggerFactory.getLogger(GatewayServer::class.java)

    private val serverSocket: ServerSocket
    private val router: Router = Router(properties.routes)
    private val filters: List<Filter>
    private val connectionPool: UpstreamConnectionPool = UpstreamConnectionPool(
        properties.connectionPool, GatewayMetrics.createConnectionPoolListener()
    )
    private val proxy: ReverseProxy = ReverseProxy(connectionPool)
    private val healthChecker: HealthChecker
    private val executor: ThreadPoolExecutor

    init {
        val healthCheckEntries = router.routes.map { route ->
            HealthCheckEntry(route.config, route.healthManager)
        }
        healthChecker = HealthChecker(healthCheckEntries, properties.healthCheck)

        filters = FilterChainFactory.create()
        logger.info("Filter pipeline: {}", filters.map { it::class.simpleName })

        val poolSize = properties.threadPoolSize
        executor = ThreadPoolExecutor(
            poolSize, poolSize,
            60L, TimeUnit.SECONDS,
            LinkedBlockingQueue(poolSize),
            ThreadPoolExecutor.AbortPolicy()
        )

        serverSocket = ServerSocket(properties.port)

        GatewayMetrics.initialize(executor, connectionPool, router.routes)
        HTTPServer.builder()
            .port(properties.metricsPort)
            .buildAndStart()
        logger.info("Prometheus metrics endpoint started on port {}", properties.metricsPort)
    }

    fun start() {
        logger.info("=== Application Gateway started on port {} ===", properties.port)
        registerShutdownHook()
        acceptLoop()
    }

    private fun registerShutdownHook() = Runtime.getRuntime()
        .addShutdownHook(Thread {
            logger.info("Application Gateway 종료 중...")
            runCatching { serverSocket.close() }

            executor.shutdown()
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }

            healthChecker.shutdown()
            connectionPool.shutdown()
        })

    private fun acceptLoop() {
        while (true) {
            // 클라이언트 연결 수락
            val clientSocket: Socket = serverSocket.accept()
            val clientIp = clientSocket.inetAddress?.hostAddress ?: "unknown"

            try {
                executor.submit {
                    processRequest(clientSocket) { request ->
                        handleRouting(request)
                    }
                }
            } catch (e: RejectedExecutionException) {
                GatewayMetrics.threadPoolRejectedTotal.inc()
                logger.warn("스레드 풀 포화, 연결 거부: clientIp={}", clientIp)
                runCatching {
                    HttpWriter.write(clientSocket.getOutputStream(), HttpResponse.serviceUnavailable())
                    clientSocket.close()
                }
            }
        }
    }

    // HTTP parsing -> filter chain -> upstream -> response
    private fun processRequest(
        clientSocket: Socket,
        routingHandler: (HttpRequest) -> HttpResponse
    ) {
//        ServerSocket과 연결 수락된 Client와의 연결
        clientSocket.use { socket ->
            socket.soTimeout = 3000
            val clientAddr = socket.inetAddress?.hostAddress ?: "unknown"
            val startNanos = System.nanoTime()

            try {
                val request = HttpParser.parse(socket.getInputStream()).copy(clientIp = clientAddr)
                logger.debug(">>> Client 요청 수신: {} {} [client={}]", request.method, request.path, clientAddr)
                val response = FilterChain(filters, routingHandler).proceed(request)
                respond(socket, request, response, startNanos)
            } catch (e: IdleConnectionException) {
//                요청을 시작하지 않은 유휴 연결 (브라우저 preconnect 등) — 응답/메트릭 없이 조용히 종료
                logger.debug("유휴 연결 종료 (요청 없음): client={}", clientAddr)
            } catch (e: Throwable) {
                respond(socket, null, handleRequestError(e), startNanos)
            }
        }
    }

    private fun respond(socket: Socket, request: HttpRequest?, response: HttpResponse, startNanos: Long) {
        GatewayMetrics.requestDuration.observe((System.nanoTime() - startNanos) / 1_000_000_000.0)
        GatewayMetrics.requestsTotal
            .labelValues(
                response.statusCode.toString(),
                request?.method ?: "UNKNOWN",
                request?.getHeader("X-Route-Id") ?: "none"
            ).inc()

        logger.debug(
            "<<< Upstream 응답, Client 전송: {} {} ({} bytes)",
            response.statusCode,
            response.reasonPhrase,
            response.body.size
        )
        response.headers["Connection"] = "close"
        runCatching { HttpWriter.write(socket.getOutputStream(), response) }
    }

    private fun handleRouting(request: HttpRequest): HttpResponse {
        val route = router.match(request.path)
            ?: return HttpResponse.notFound()
        request.path = route.rewritePath(request.path)
        request.setHeader("X-Route-Id", route.id)

        generateSequence { route.chooseTarget() }
            .forEach { target ->
                try {
                    val response = proxy.forward(request, target, route.id)
                    return response
                } catch (e: UpstreamUnreachableException) {
                    GatewayMetrics.failoverTotal.labelValues(route.id).inc()
                    route.healthManager.markUnhealthy(target).also {
                        logger.warn("Upstream 도달 불가, 다른 타겟으로 재시도: {}:{} — {}", target.host, target.port, e.message)
                    }
                }
            }

        return HttpResponse.serviceUnavailable()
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
}
