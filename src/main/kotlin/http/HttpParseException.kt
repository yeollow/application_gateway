package gateway.http

open class HttpParseException(message: String) : RuntimeException(message)

class ContentTooLargeException(message: String) : HttpParseException(message)

class UriTooLongException(message: String) : HttpParseException(message)

class MethodNotImplementedException(message: String) : HttpParseException(message)

class MethodNotAllowedException(message: String) : HttpParseException(message)
