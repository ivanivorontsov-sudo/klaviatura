package ru.klaviatura

import org.junit.Assume.assumeTrue
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Помощник для тестов, которые ходят в живую сеть: временные сбои чужих серверов
 * (HTTP 5xx, 429, таймауты, обрывы соединения) повторяются несколько раз, а затем тест
 * пропускается (assume), а не роняет сборку. Настоящие ошибки (404, неверный размер,
 * сломанная логика) по-прежнему валят тест.
 */
object NetRetry {
    const val ATTEMPTS = 3

    class Transient(message: String) : IOException(message)

    fun isTransientText(s: String?): Boolean {
        val t = (s ?: "").lowercase()
        return "временная ошибка" in t || "timed out" in t || "timeout" in t ||
            "connection reset" in t || "broken pipe" in t || "загрузка оборвалась" in t ||
            "unexpected end of stream" in t || Regex("http (5\\d\\d|429)").containsMatchIn(t)
    }

    fun isTransient(e: Throwable): Boolean = when (e) {
        is Transient, is SocketTimeoutException, is ConnectException, is UnknownHostException -> true
        is SocketException -> true
        else -> isTransientText(e.message) || (e.cause?.let { it !== e && isTransient(it) } ?: false)
    }

    fun isTransientHttp(code: Int) = code == 429 || code in 500..599

    /** выполняет [block], повторяя при временных сбоях; если сбой не прошёл — пропускает тест */
    fun <T> retrying(what: String, block: () -> T): T {
        var last: Throwable? = null
        for (i in 1..ATTEMPTS) {
            try { return block() } catch (e: Throwable) {
                if (!isTransient(e)) throw e
                last = e
                println("временный сбой ($what), попытка $i из $ATTEMPTS: ${e.message}")
                if (i < ATTEMPTS) Thread.sleep(3000L * i)
            }
        }
        assumeTrue("пропуск: сервер временно недоступен ($what): ${last?.message}", false)
        throw IllegalStateException("unreachable")
    }
}
