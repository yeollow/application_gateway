package gateway.http

open class HttpParseException(message: String) : RuntimeException(message)

class ContentTooLargeException(message: String) : HttpParseException(message)
