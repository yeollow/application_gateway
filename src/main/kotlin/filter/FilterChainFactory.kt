package gateway.filter

import org.slf4j.LoggerFactory

/**
 * Filter 생성 Factory
 *
 * 필터 체인 순서:
 *   AccessLog → RequestId
 */
object FilterChainFactory {

    private val logger = LoggerFactory.getLogger(FilterChainFactory::class.java)

    fun create(): List<Filter> = buildList {
        add(AccessLogFilter())
        add(RequestIdFilter())
    }.also { filters ->
        filters.forEach { logger.info("필터 활성화: {}", it::class.simpleName) }
    }
}
