package gateway.config

object ConfigLoader {

    fun load(): GatewayProperties = GatewayProperties(routes = routes())

    private fun routes(): List<RouteConfig> = listOf(
        routeConfig(
            id = "quizgo-game-api",
            path = "/**",
            prefixPath = "/api/v1",
            targets = listOf("localhost:8080","localhost:8081","localhost:8082")
        )
    )

    private fun routeConfig(
        id: String,
        path: String,
        targets: List<String>,
        prefixPath: String = "",
        healthCheck: HealthCheckStrategyConfig = HealthCheckStrategyConfig.Tcp()
    ) = RouteConfig(
        id = id,
        pathPattern = path,
        prefixPath = prefixPath,
        targets = targets.map { TargetConfig.parse(it) },
        healthCheck = healthCheck
    )
}
