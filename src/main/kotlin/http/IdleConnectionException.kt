package gateway.http

class IdleConnectionException : RuntimeException("요청 없이 유휴 상태로 타임아웃")
