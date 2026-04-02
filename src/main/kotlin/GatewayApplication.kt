package gateway

import gateway.config.ConfigLoader

fun main() = GatewayServer(ConfigLoader.load())
    .start()
