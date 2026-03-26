package gateway.redis

import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Raw Socket 기반 Redis RESP 클라이언트
 *
 * RESP2 프로토콜을 직접 구현하여 Redis와 통신한다.
 * 블랙리스트 조회(EXISTS) 등 단순 명령에 사용한다.
 *
 * 연결 전략:
 *   - 단일 persistent connection을 유지한다
 *   - 연결이 끊어지면 다음 호출 시 자동 재연결한다
 *   - 모든 명령은 synchronized로 직렬화된다
 *   - 연결 실패/타임아웃 시 예외를 던져 호출자가 fail-open 처리한다
 */
class RedisClient(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 1000,
    private val readTimeoutMs: Int = 1000
) {
    private val logger = LoggerFactory.getLogger(RedisClient::class.java)

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var input: InputStream? = null

    /**
     * Redis EXISTS 명령을 실행한다.
     *
     * @param key 확인할 키
     * @return 키가 존재하면 true
     * @throws RedisException 연결 실패 또는 프로토콜 오류 시
     */
    fun exists(key: String): Boolean {
        val reply = execute("EXISTS", key)
        return reply == 1L
    }

    /**
     * RESP 명령을 전송하고 응답을 파싱한다.
     * synchronized로 연결을 직렬화하여 thread-safety를 보장한다.
     */
    @Synchronized
    private fun execute(vararg args: String): Long {
        try {
            ensureConnected()
            sendCommand(output!!, args)
            return parseIntegerReply(input!!)
        } catch (e: SocketTimeoutException) {
            closeQuietly()
            logger.warn("Redis 타임아웃: {}:{} — {}", host, port, e.message)
            throw RedisException("Redis timeout", e)
        } catch (e: RedisException) {
            closeQuietly()
            throw e
        } catch (e: Exception) {
            closeQuietly()
            logger.warn("Redis 통신 오류: {}:{} — {}", host, port, e.message)
            throw RedisException("Redis communication error", e)
        }
    }

    private fun ensureConnected() {
        if (socket != null && !socket!!.isClosed && socket!!.isConnected) return
        closeQuietly()

        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
        sock.soTimeout = readTimeoutMs

        socket = sock
        output = sock.getOutputStream()
        input = BufferedInputStream(sock.getInputStream())
    }

    private fun closeQuietly() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        output = null
        input = null
    }

    /**
     * RESP2 Array 형식으로 명령을 바이트로 직접 작성한다.
     */
    private fun sendCommand(output: OutputStream, args: Array<out String>) {
        val buf = ByteArrayOutputStream()
        buf.write("*${args.size}\r\n".toByteArray())
        for (arg in args) {
            val argBytes = arg.toByteArray(Charsets.UTF_8)
            buf.write("\$${argBytes.size}\r\n".toByteArray())
            buf.write(argBytes)
            buf.write(CRLF)
        }
        output.write(buf.toByteArray())
        output.flush()
    }

    /**
     * RESP Integer 응답을 파싱한다.
     * 형식: ":1\r\n" → 1
     */
    private fun parseIntegerReply(input: InputStream): Long {
        val line = readLine(input)
        return when {
            line.startsWith(':') -> line.substring(1).toLong()
            line.startsWith('-') -> throw RedisException("Redis error: ${line.substring(1)}")
            else -> throw RedisException("Unexpected RESP reply type: ${line.firstOrNull()}")
        }
    }

    /**
     * InputStream에서 CRLF로 끝나는 한 줄을 읽는다.
     * BufferedReader 대신 직접 읽어 바이트 단위 제어를 유지한다.
     */
    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) throw RedisException("Unexpected end of stream")
            if (b == '\r'.code) {
                input.read() // consume \n
                break
            }
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    companion object {
        private val CRLF = "\r\n".toByteArray()
    }
}

class RedisException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
