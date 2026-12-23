package ru.klaviatura

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.klaviatura.voice.ModelDownloader
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

/** real network test of the exact code path the keyboard uses (skipped when offline) */
class ModelDownloaderTest {
    private fun online() = try { InetAddress.getByName("huggingface.co"); System.getenv("KL_NO_NET") == null } catch (e: Exception) { false }

    @Test fun allMirrorsRespond() {
        assumeTrue(online())
        for ((lang, urls) in ModelDownloader.MIRRORS) for (u in urls) {
            val len = NetRetry.retrying(u) {
                val c = ModelDownloader.open(u)
                try { c.contentLengthLong } finally { c.disconnect() }
            }
            println("$lang $u -> $len")
            assertTrue("$u size $len", len > 30_000_000)
        }
    }

    @Test fun downloadAndInstallRu_fallsBackFromBrokenMirror() {
        assumeTrue(online())
        NetRetry.retrying("загрузка ru") {
            val dir = Files.createTempDirectory("kl").toFile()
            try {
                val dest = File(dir, "ru")
                var progressCalls = 0; var unzip = false; val failed = ArrayList<String>()
                val urls = listOf("https://alphacephei.com/vosk/models/does-not-exist.zip") + ModelDownloader.MIRRORS["ru"]!!
                try {
                    ModelDownloader.download("ru", dest, object : ModelDownloader.Listener {
                        override fun onProgress(done: Long, total: Long, mirror: Int) { progressCalls++ }
                        override fun onUnzip() { unzip = true }
                        override fun onMirrorFailed(url: String, error: String) { failed.add(error) }
                    }, urls)
                } catch (e: java.io.IOException) {
                    // все зеркала не ответили: повторяем только если реальные зеркала упали временно
                    val extra = failed.drop(1)
                    if (extra.isNotEmpty() && extra.all { NetRetry.isTransientText(it) }) throw NetRetry.Transient(e.message ?: "")
                    throw e
                }
                // первая ошибка — заведомо битое зеркало (404), это не временный сбой
                assertTrue("битое зеркало должно дать постоянную ошибку: ${failed.firstOrNull()}",
                    failed.isNotEmpty() && !NetRetry.isTransientText(failed[0]))
                val extra = failed.drop(1)
                if (extra.isNotEmpty() && extra.all { NetRetry.isTransientText(it) }) throw NetRetry.Transient(extra.joinToString("; "))
                assertTrue("лишние ошибки зеркал: $failed", failed.size == 1)
                assertTrue(progressCalls > 10 && unzip)
                assertTrue(ModelDownloader.isModelDir(dest))
            } finally { dir.deleteRecursively() }
        }
    }
}
