package gateway.pool

import java.net.Socket

class PooledConnection(
    val socket: Socket,
    val createdAt: Long = System.currentTimeMillis()
) {
    @Volatile
    var lastUsedAt: Long = createdAt
        private set

    fun markLastUsed() {
        lastUsedAt = System.currentTimeMillis()
    }

    //  connection 여부, JVM 로컬 상태 (half-close 미감지)
    fun isAlive(): Boolean = !socket.isClosed && socket.isConnected

    fun isIdleExpired(idleTimeoutMs: Long): Boolean =
        System.currentTimeMillis() - lastUsedAt > idleTimeoutMs

    fun close() {
        runCatching { socket.close() }
    }
}
