package gateway.pool

import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

class Connection(
    val socket: Socket,
    val createdAt: Long = System.currentTimeMillis()
) {
    @Volatile
    var lastUsedAt: Long = createdAt
        private set

    private val usageCount = AtomicInteger(0)

    fun markLastUsed() {
        lastUsedAt = System.currentTimeMillis()
    }

    fun markUsed() {
        usageCount.incrementAndGet()
    }

    fun usage(): Int = usageCount.get()

    fun isExhausted(maxUsage: Int): Boolean = usageCount.get() >= maxUsage

    //  connection 여부, JVM 로컬 상태 (half-close 미감지)
    fun isAlive(): Boolean = !socket.isClosed && socket.isConnected

    fun isIdleExpired(idleTimeoutMs: Long): Boolean =
        System.currentTimeMillis() - lastUsedAt > idleTimeoutMs

    fun close() {
        runCatching { socket.close() }
    }
}
