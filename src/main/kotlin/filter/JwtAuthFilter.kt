package gateway.filter

import gateway.config.JwtConfig
import gateway.http.HttpRequest
import gateway.http.HttpResponse
import gateway.redis.RedisClient
import io.jsonwebtoken.Claims
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import javax.crypto.SecretKey

class JwtAuthFilter(
    jwtConfig: JwtConfig,
    private val redisClient: RedisClient
) : Filter {

    companion object {
        private const val BLACKLIST_KEY_PREFIX = "{auth}:blacklist:"
    }

    private val logger = LoggerFactory.getLogger(JwtAuthFilter::class.java)

    private val secretKey: SecretKey = run {
        val secretBytes = jwtConfig.secret.toByteArray(Charsets.UTF_8)
        Keys.hmacShaKeyFor(secretBytes)
    }

    //    인증 스킵 경로 목록
    private val exactPaths: Set<String> = jwtConfig.publicPaths.filter { !it.endsWith("/*") }.toSet()
    private val prefixPaths: List<String> = jwtConfig.publicPaths
        .filter { it.endsWith("/*") }
        .map { it.removeSuffix("*") }

    //    검증 결과를 위한 private sealed class
    private sealed class AuthResult {
        data class Success(val claims: Claims) : AuthResult()
        data class Failure(val reason: String) : AuthResult()
    }

    override fun doFilter(request: HttpRequest, chain: FilterChain): HttpResponse {
//        public이면 인증 스킵
        if (isPublicPath(request.path)) {
            logger.debug("인증 스킵 (public path): {} {}", request.method, request.path)
            return chain.proceed(request)
        }

//        authenticate에 따라 sealed class 검증 결과를 반환.
        return when (val result = authenticate(request)) {
            is AuthResult.Failure -> unauthorized(result.reason)
            is AuthResult.Success -> {
                setJwtClaimsHeaders(request, result.claims)
                chain.proceed(request)
            }
        }
    }

    private fun isPublicPath(path: String): Boolean =
        path in exactPaths || prefixPaths.any { path.startsWith(it) }

    //    request에서 jwt token을 parsing하고 verify / validate
    private fun authenticate(request: HttpRequest): AuthResult {
        val token = extractBearerToken(request)
            ?: return AuthResult.Failure("Authentication required")

        return runCatching { verifyToken(token) }
            .map { claims -> validateClaims(request = request, token = token, claims = claims) }
            .getOrElse { e -> handleAuthException(e) }
    }

    private fun validateClaims(request: HttpRequest, token: String, claims: Claims): AuthResult {
        if (claims["type"]?.toString() != "access") {
            logger.debug("JWT type 불일치: expected=access, actual={}", claims["type"])
            return AuthResult.Failure("Invalid token type")
        }

        if (isBlacklisted(token)) {
            logger.debug("블랙리스트 토큰: path={}", request.path)
            return AuthResult.Failure("Token has been revoked")
        }

        return AuthResult.Success(claims)
    }

    private fun handleAuthException(e: Throwable): AuthResult.Failure = when (e) {
        is ExpiredJwtException -> {
            logger.debug("JWT 만료: {}", e.message)
            AuthResult.Failure("Token expired")
        }

        is JwtException -> {
            logger.debug("JWT 검증 실패: {}", e.message)
            AuthResult.Failure("Invalid token")
        }

        else -> {
            logger.error("JWT 처리 중 예외", e)
            AuthResult.Failure("Authentication error")
        }
    }

    private fun extractBearerToken(request: HttpRequest): String? {
        val authHeader = request.getHeader("Authorization")
        if (authHeader == null || !authHeader.startsWith("Bearer ", ignoreCase = true)) {
            logger.debug("Authorization 헤더 없음: {} {}", request.method, request.path)
            return null
        }
        return authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    private fun verifyToken(token: String): Claims = Jwts.parser()
        .verifyWith(secretKey)
        .build()
        .parseSignedClaims(token)
        .payload


    private fun setJwtClaimsHeaders(request: HttpRequest, claims: Claims) {
        val userId = claims["user_id"]?.toString()?.also { request.setHeader("X-User-Id", it) }
        claims["external_user_id"]?.toString()?.let { request.setHeader("X-External-User-Id", it) }
        logger.debug("JWT 인증 성공: userId={}, path={}", userId, request.path)
    }

//    quizgo 에서 blacklist key 규칙을 JWT 토큰 원문을 SHA-256으로 해싱하여 16자리를 key로 사용
    private fun isBlacklisted(token: String): Boolean = runCatching {
        redisClient.exists("$BLACKLIST_KEY_PREFIX${hashToken(token)}")
    }.getOrElse { e ->
        logger.warn("블랙리스트 조회 실패 (fail-open): {}", e.message)
        false
    }

    private fun hashToken(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .substring(0, 16)

    private fun unauthorized(reason: String): HttpResponse {
        val body = """{"status":"fail","data":{"errorCode":"unauthorized","message":"$reason"}}"""
        return HttpResponse.unauthorized(body)
    }
}
