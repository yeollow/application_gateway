package gateway.filter

import gateway.http.HttpRequest
import gateway.http.HttpResponse
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 접근 로그 필터 (최외곽)
 *
 * 모든 요청에 대해 구조화된 JSON 접근 로그를 기록한다.
 * FilterChain의 가장 바깥에 위치하여 전체 처리 시간을 측정한다.
 *
 * 로그 형식 (JSON):
 * {
 *   "timestamp": "2026-03-23T12:00:45.123Z",
 *   "requestId": "550e8400-...",
 *   "clientIp": "203.0.113.50",
 *   "method": "POST",
 *   "path": "/api/v1/topics/15/complete",
 *   "statusCode": 200,
 *   "elapsedMs": 142,
 *   "userId": "123"
 * }
 */
class AccessLogFilter : Filter {

    private val logger = LoggerFactory.getLogger("ACCESS_LOG_FILTER")

    private val timestampFormatter = DateTimeFormatter
        .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC)

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
        val startTime = System.currentTimeMillis()

        // 파이프라인 실행
        val response = chain.proceed(request)

        // 응답 후 로그 기록
        val elapsedMs = System.currentTimeMillis() - startTime
        logAccess(request, response, elapsedMs)

        return response
    }

    private fun logAccess(request: HttpRequest, response: HttpResponse, elapsedMs: Long) {
        val fields = mapOf(
            "timestamp" to timestampFormatter.format(Instant.now()),
            "requestId" to (request.getHeader("X-Request-Id") ?: "-"),
            "clientIp" to request.clientIp,
            "method" to request.method,
            "path" to request.path,
            "statusCode" to response.statusCode,
            "elapsedMs" to elapsedMs,
            "userId" to (request.getHeader("X-User-Id") ?: "-"),
        )

//        https://datatracker.ietf.org/doc/html/rfc8259#section-4, RFC 8259 JSON Object는 중괄호로 감싸고 name / value 쌍을 쉼표로 구분하는 구조.
        val logLine = fields.entries.joinToString(",", "{", "}") { (k, v) ->
            when (v) {
                is Number -> "\"$k\":$v"
                else -> "\"$k\":\"${escapeJson(v.toString())}\""
            }
        }

        when {
            response.statusCode >= 500 -> logger.error(logLine)
            response.statusCode >= 400 -> logger.warn(logLine)
            else -> logger.info(logLine)
        }
    }
//https://datatracker.ietf.org/doc/html/rfc8259#section-7,
// RFC 8259 Json Object의 문자열 처리는 반드시 큰 따옴표로 감싸야 함, Escape 처리
    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append("\\u${ch.code.toString(16).padStart(4, '0')}") else append(ch)
            }
        }
    }
}
