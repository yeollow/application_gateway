package gateway.routing

import gateway.config.RouteConfig
import gateway.config.TargetConfig
import gateway.loadbalance.LoadBalancer
import gateway.loadbalance.RoundRobinBalancer

class Route(
    val id: String,
    val pathPattern: String,
    val targets: List<TargetConfig>,
    val prefixPath: String = "",
    private val loadBalancer: LoadBalancer = RoundRobinBalancer()
) {
    private val pathRegex: Regex = pathPattern
        .replace("/**", "(/.*)?")
        .replace("/*", "/[^/]+")
        .let { Regex("^$it$") }

    fun matches(path: String): Boolean = pathRegex.matches(path)

    fun chooseTarget(): TargetConfig = loadBalancer.choose(targets)

    companion object {
        fun from(config: RouteConfig): Route {
            require(config.pathPattern.isNotEmpty()) {
                "Route '${config.id}'에 pathPattern이 없습니다"
            }
            require(config.targets.isNotEmpty()) {
                "Route '${config.id}'에 targets이 없습니다"
            }
            return Route(
                id = config.id,
                pathPattern = config.pathPattern,
                targets = config.targets,
                prefixPath = config.prefixPath
            )
        }
    }
}
