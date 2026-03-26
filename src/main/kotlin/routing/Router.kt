package gateway.routing

import gateway.config.RouteConfig
import org.slf4j.LoggerFactory

class Router(routeConfigs: List<RouteConfig>) {

    private val logger = LoggerFactory.getLogger(Router::class.java)

//    longest prefix match
    val routes: List<Route> = routeConfigs
        .map { Route.from(it) }
        .sortedByDescending { it.pathPattern.length }

    init {
        logger.info("라우트 {} 개 등록", routes.size)
        routes.forEach { route ->
            logger.info("  {} → {} (targets: {})", route.pathPattern, route.id, route.targets.size)
        }
    }

    fun match(path: String): Route? {
        return routes.firstOrNull { it.matches(path) }
    }
}
