package gateway.proxy

import gateway.config.TargetConfig
import gateway.http.HttpParser
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.io.IOException

class ReverseProxy(
    private val connectTimeoutMs: Int = 3000,
    private val readTimeoutMs: Int = 5000
) {
    private val logger = LoggerFactory.getLogger(ReverseProxy::class.java)

    fun forward(request: HttpRequest, target: TargetConfig, prefixPath: String = ""): HttpResponse {
        val upstream = "${target.host}:${target.port}"
        val upstreamRequest = buildUpstreamRequest(request = request, prefixPath = prefixPath, target = target)
        return sendToUpstream(upstream = upstream, target = target, request = upstreamRequest)
    }

    private fun buildUpstreamRequest(
        request: HttpRequest,
        target: TargetConfig,
        prefixPath: String
    ): HttpRequest {
//        upstream host 지정
        request.setHeader("Host", "${target.host}:${target.port}")
//        socket 응답 후 커넥션 제거 (connection pool + keep-alive로 개선 고민)
        request.setHeader("Connection", "close")
//        proxy 관여를 통해 유실되는 정보 보존
        request.setHeader("Forwarded", "for=${request.clientIp};proto=http;by=quizgo-gateway")

        return if (prefixPath.isNotEmpty()) {
            request.copy(path = prefixPath + request.path)
        } else {
            request
        }
    }

    private fun sendToUpstream(
        request: HttpRequest,
        target: TargetConfig,
        upstream: String
    ): HttpResponse = runCatching {
//        upstream, TCP 연결 후 요청 reverse proxy
        val socket = Socket().apply {
            connect(InetSocketAddress(target.host, target.port), connectTimeoutMs)
            soTimeout = readTimeoutMs
        }

        socket.use { sock ->
            writeRequest(sock.getOutputStream(), request)
            val response = HttpParser.parseResponse(sock.getInputStream())
            val requestId = request.getHeader("X-Request-Id") ?: "-"
            logger.info("[{}] {} {} → {}  {}", requestId, request.method, request.path, upstream, response.statusCode)
            response
        }
    }.getOrElse { e -> handleUpstreamError(e, upstream) }

    private fun handleUpstreamError(e: Throwable, upstream: String): HttpResponse = when (e) {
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

    //    HTTP 요청 stream 직렬화 전송
    private fun writeRequest(output: OutputStream, request: HttpRequest) {
        val sb = StringBuilder()

        sb.append("${request.method} ${request.path} ${request.httpVersion}\r\n")

        request.headers.forEach { (key, value) ->
            sb.append("$key: $value\r\n")
        }

        sb.append("\r\n")

        if (request.body.isNotEmpty()) {
            sb.append(request.body)
        }

        val raw = sb.toString()
        logger.debug(">>> Upstream 요청:\n{}", raw)
        output.write(raw.toByteArray(Charsets.UTF_8))
        output.flush()
        logger.debug("\n")
    }
}
