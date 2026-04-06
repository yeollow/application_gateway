package gateway.proxy

class UpstreamUnreachableException(
    message: String
) : RuntimeException(message)
