package ru.klaviatura

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.klaviatura.glide.GlideDecoder
import ru.klaviatura.glide.Lexicon
import java.io.File
import kotlin.random.Random

/** 1.6.0: modern words (вайбкодинг, промпт, дипсик ...) and words added after loading are swipeable */
class GlideModernWordsTest {
    private fun file(name: String) = listOf("src/main/assets/glide/$name", "app/src/main/assets/glide/$name").map { File(it) }.first { it.exists() }

    @Test fun wordsAddedAfterLoadingAreIndexedForTheHeadPass() {
        val lex = Lexicon.parse("t", sequenceOf("привет\t100", "пока\t50"))
        assertTrue(lex.byFirstExtra.isEmpty())
        lex.addOrBoost("промпт", 4000)
        assertEquals(1, lex.byFirstExtra['п']?.n)
        lex.addOrBoost("пока", 4000) // boosting an existing word also makes it visible to the head pass
        assertEquals(2, lex.byFirstExtra['п']?.n)
    }

    @Test fun modernWordsAreRecognised() {
        val ru = GlideBenchTest.lex("ru")
        file("ru_modern.tsv").readLines().forEach { val t = it.indexOf('\t'); if (t > 0) ru.addOrBoost(it.substring(0, t), it.substring(t + 1).toLong()) }
        val dec = GlideDecoder(GlideBenchTest.ru11)
        val words = listOf("вайбкодинг", "вайбкодер", "промпт", "нейросеть", "дипсик", "дедлайн", "скриншот", "задеплоить")
        var top1 = 0; var n = 0
        for (w in words) for (seed in 0 until 3) {
            val (x, y) = GlideBenchTest.gesture(GlideBenchTest.ru11, w, Random(w.hashCode() + seed))
            val out = dec.decode(x, y, x.size, listOf(ru to 0.0)).map { it.word }
            n++; if (out.firstOrNull() == w) top1++
        }
        println("[modern] top1 $top1/$n")
        assertTrue("modern words top1 $top1/$n", top1 >= n * 0.85)
    }
}
