package gateway.proxy

import gateway.config.TargetConfig
import gateway.http.HttpParser
import gateway.metrics.GatewayMetrics
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.http.HttpWriter
import gateway.pool.ConnectionPoolException
import gateway.pool.UpstreamConnectionPool
import org.slf4j.LoggerFactory
import java.io.EOFException
import java.net.SocketTimeoutException

class ReverseProxy(
    private val connectionPool: UpstreamConnectionPool,
    private val readTimeoutMs: Int = 5000
) {
    private val logger = LoggerFactory.getLogger(ReverseProxy::class.java)

    fun forward(request: HttpRequest, target: TargetConfig, routeId: String): HttpResponse {
        val upstream = "${target.host}:${target.port}"
        setUpstreamHeaders(request, target)

        return runCatching { sendToUpstream(request, target, upstream, routeId) }
            .getOrElse { handleUpstreamError(it, upstream) }
    }

    private fun sendToUpstream(request: HttpRequest, target: TargetConfig, upstream: String, routeId: String): HttpResponse =
        connectionPool.useConnection(target) { entry ->
            entry.socket.soTimeout = readTimeoutMs

            val startNanos = System.nanoTime()
            HttpWriter.writeRequest(entry.socket.getOutputStream(), request)
            val response = HttpParser.parseResponse(entry.socket.getInputStream())
            val durationSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0
            GatewayMetrics.upstreamDuration
                .labelValues(routeId, upstream)
                .observe(durationSeconds)

            val requestId = request.getHeader("X-Request-Id") ?: "-"
            logger.info("[{}] {} {} → {} {}", requestId, request.method, request.path, upstream, response.statusCode)

            if (response.headers["connection"]?.lowercase() == "close") {
                entry.close()
            }
            response
        }

    private fun setUpstreamHeaders(request: HttpRequest, target: TargetConfig) {
        request.setHeader("Host", "${target.host}:${target.port}")
        request.setHeader("Connection", "keep-alive")
        request.setHeader("Forwarded", "for=${request.clientIp};proto=http;by=quizgo-gateway")
    }

    private fun handleUpstreamError(e: Throwable, upstream: String): HttpResponse = when (e) {
        is ConnectionPoolException -> {
            logger.warn("커넥션 풀 고갈: {} — {}", upstream, e.message)
            HttpResponse.serviceUnavailable()
        }

        is SocketTimeoutException -> {
            logger.error("Upstream 응답 타임아웃: {} — {}", upstream, e.message)
            HttpResponse.gatewayTimeout()
        }

        is EOFException -> {
            logger.warn("Upstream 연결 종료: {} — {}", upstream, e.message)
            HttpResponse.serviceUnavailable()
        }

        else -> {
            logger.error("Upstream 도달 불가: {} — {}", upstream, e.message)
            throw UpstreamUnreachableException("$upstream: ${e.message}")
        }
    }
}
