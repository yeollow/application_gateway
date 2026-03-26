package gateway.filter

import gateway.config.GatewayProperties
import gateway.ratelimit.InMemoryRateLimiter
import gateway.redis.RedisClient
import org.slf4j.LoggerFactory

/**
 * Filter 생성 Factory
 *
 * 필터 체인 순서:
 *   AccessLog → HeaderSanitize → RequestId → RateLimit → JwtAuth → GatewaySecret
 */
object FilterChainFactory {

    private val logger = LoggerFactory.getLogger(FilterChainFactory::class.java)

    fun create(properties: GatewayProperties): List<Filter> {
        require(properties.jwt.secret.isNotEmpty()) { "JWT secret이 설정되지 않았습니다." }
        require(properties.secret.isNotEmpty()) { "Gateway secret이 설정되지 않았습니다." }

        val rateLimiter = createRateLimiter(properties)
        val redisClient = createRedisClient(properties)

        return buildList {
            add(AccessLogFilter())
            add(HeaderSanitizeFilter())
            add(RequestIdFilter())
            add(RateLimitFilter(rateLimiter))
            add(JwtAuthFilter(properties.jwt, redisClient))
            add(GatewaySecretFilter(properties.secret))
        }.also { filters ->
            filters.forEach { logger.info("필터 활성화: {}", it::class.simpleName) }
        }
    }

    private fun createRateLimiter(properties: GatewayProperties): InMemoryRateLimiter {
        logger.info(
            "RateLimiter 생성: capacity={}, refillRate={}/s",
            properties.rateLimiter.bucketSize, properties.rateLimiter.requestsPerSecond
        )
        return InMemoryRateLimiter(
            capacity = properties.rateLimiter.bucketSize,
            refillRate = properties.rateLimiter.requestsPerSecond
        )
    }

    private fun createRedisClient(properties: GatewayProperties): RedisClient {
        logger.info("Redis 연결: {}:{}", properties.redis.host, properties.redis.port)
        return RedisClient(
            host = properties.redis.host,
            port = properties.redis.port,
            connectTimeoutMs = properties.redis.connectTimeoutMs,
            readTimeoutMs = properties.redis.readTimeoutMs
        )
    }
}
