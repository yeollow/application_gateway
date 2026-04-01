package gateway.proxy

import gateway.config.TargetConfig
import gateway.http.HttpParser
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.http.HttpWriter
import gateway.pool.ConnectionPoolException
import gateway.pool.UpstreamConnectionPool
import org.slf4j.LoggerFactory
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.io.IOException

class ReverseProxy(
    private val connectionPool: UpstreamConnectionPool,
    private val readTimeoutMs: Int = 5000
) {
    private val logger = LoggerFactory.getLogger(ReverseProxy::class.java)

    fun forward(request: HttpRequest, target: TargetConfig, prefixPath: String = ""): HttpResponse {
        val upstream = "${target.host}:${target.port}"
        val upstreamRequest = buildUpstreamRequest(request = request, prefixPath = prefixPath, target = target)

        return runCatching { sendToUpstream(upstreamRequest, target, upstream) }
            .getOrElse { handleUpstreamError(it, upstream) }
    }

    private fun sendToUpstream(request: HttpRequest, target: TargetConfig, upstream: String): HttpResponse =
        connectionPool.useConnection(target) { entry ->
            entry.socket.soTimeout = readTimeoutMs
            HttpWriter.writeRequest(entry.socket.getOutputStream(), request)
            val response = HttpParser.parseResponse(entry.socket.getInputStream())

            val requestId = request.getHeader("X-Request-Id") ?: "-"
            logger.info("[{}] {} {} → {} {}", requestId, request.method, request.path, upstream, response.statusCode)

            if (response.headers["Connection"]?.lowercase() == "close") {
                entry.close()
            }
            response
        }

    private fun buildUpstreamRequest(
        request: HttpRequest,
        target: TargetConfig,
        prefixPath: String
    ): HttpRequest {
        request.setHeader("Host", "${target.host}:${target.port}")
        request.setHeader("Connection", "keep-alive")
        request.setHeader("Forwarded", "for=${request.clientIp};proto=http;by=quizgo-gateway")

        return if (prefixPath.isNotEmpty()) {
            request.copy(path = prefixPath + request.path)
        } else {
            request
        }
    }

    private fun handleUpstreamError(e: Throwable, upstream: String): HttpResponse = when (e) {
        is ConnectionPoolException -> {
            logger.warn("커넥션 풀 고갈: {} — {}", upstream, e.message)
            HttpResponse.serviceUnavailable()
        }

        is ConnectException -> {
            logger.error("Upstream 연결 실패: {} — {}", upstream, e.message)
            HttpResponse.badGateway()
        }

        is SocketTimeoutException -> {
            logger.error("Upstream 응답 타임아웃: {} — {}", upstream, e.message)
            HttpResponse.gatewayTimeout()
        }

        is IOException -> {
            logger.error("Upstream 통신 오류: {} — {}", upstream, e.message)
            HttpResponse.badGateway(
                """{"error":"Bad Gateway","message":"Upstream communication error: ${e.message}"}"""
            )
        }

        else -> throw e
    }
}
