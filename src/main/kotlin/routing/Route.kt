package gateway.routing

import gateway.config.RouteConfig
import gateway.config.TargetConfig
import gateway.health.TargetHealthManager
import gateway.loadbalance.LoadBalancer
import gateway.loadbalance.RoundRobinBalancer

class Route(
    val config: RouteConfig,
    val healthManager: TargetHealthManager = TargetHealthManager(config.targets),
    private val loadBalancer: LoadBalancer = RoundRobinBalancer()
) {
    val id: String get() = config.id
    val pathPattern: String get() = config.pathPattern
    val targets: List<TargetConfig> get() = config.targets
    val prefixPath: String get() = config.prefixPath

    private val pathRegex: Regex = pathPattern
        .replace("/**", "(/.*)?")
        .replace("/*", "/[^/]+")
        .let { Regex("^$it$") }

    fun matches(path: String): Boolean = pathRegex.matches(path)

    fun rewritePath(path: String): String {
        val staticPrefix = pathPattern.replace("/**", "")
            .replace("/*", "")
        val strippedPath = path.removePrefix(staticPrefix)
            .ifEmpty { "/" }

        return prefixPath + strippedPath
    }

    fun chooseTarget(): TargetConfig? =
        healthManager.getHealthyTargets()
            .ifEmpty { return null }
            .let { loadBalancer.choose(it) }

    companion object {
        fun from(config: RouteConfig): Route {
            require(config.pathPattern.isNotEmpty()) {
                "Route '${config.id}'에 pathPattern이 없습니다"
            }
            require(config.targets.isNotEmpty()) {
                "Route '${config.id}'에 targets이 없습니다"
            }
            return Route(config)
        }
    }
}
