package ru.klaviatura

import org.junit.Assert.assertTrue
import org.junit.Test
import ru.klaviatura.glide.GlideDecoder
import ru.klaviatura.glide.Lexicon
import java.io.File
import kotlin.random.Random

/**
 * 1.6.4: rare Russian word forms must be reachable by swipe.
 * Before 1.6.4 the long-form pass scanned only 8192 words of length >= 8, and forms of 5–7 letters
 * outside the 150k head were scanned only when the head pass was not "convincing", so words like
 * «воротить» and «сверься» never appeared among the candidates.
 */
class GlideRareFormsTest {
    private fun file(name: String) = listOf("src/main/assets/glide/$name", "app/src/main/assets/glide/$name").map { File(it) }.first { it.exists() }

    private fun lexicons(): List<Pair<Lexicon, Double>> {
        val ru = GlideBenchTest.lex("ru")
        for (name in listOf("ru_slang.tsv", "ru_modern.tsv")) file(name).readLines().forEach { line ->
            val t = line.indexOf('\t'); if (t > 0) ru.addOrBoost(line.substring(0, t), line.substring(t + 1).trim().toLongOrNull() ?: 1L)
        }
        val priority = Lexicon.parse("ru_priority", file("ru_priority.tsv").readLines().asSequence())
        return listOf(priority to 0.0, ru to 0.0)
    }

    private fun ranks(words: List<String>, lex: List<Pair<Lexicon, Double>>, seeds: Int = 3): Map<String, List<Int>> {
        val d = GlideDecoder(GlideBenchTest.ru11)
        return words.associateWith { w ->
            (0 until seeds).map { seed ->
                val (x, y) = GlideBenchTest.gesture(GlideBenchTest.ru11, w, Random(w.hashCode() * 131 + seed))
                d.decode(x, y, x.size, lex).map { it.word.replace('ё', 'е') }.indexOf(w.replace('ё', 'е'))
            }
        }
    }

    @Test fun ivansRareWordsAreInTop3() {
        val lex = lexicons()
        val words = listOf("крикливых", "править", "воротить", "сверься")
        val r = ranks(words, lex)
        println("[rare-named] " + r)
        for (w in words) {
            val inTop3 = r[w]!!.count { it in 0..2 }
            assertTrue("'$w' in top-3 only $inTop3/3: " + r[w], inTop3 >= 2)
        }
    }

    @Test fun rareFormsSampleIsUsable() {
        val lex = lexicons()
        val ru = lex[1].first
        val rnd = Random(1311)
        val rare = (0 until ru.size).filter { ru.logf[it] < 0.8f && ru.word(it).length in 6..14 && ru.word(it).all { c -> c in 'а'..'я' } }
        val sample = List(200) { ru.word(rare[rnd.nextInt(rare.size)]) }
        val r = ranks(sample, lex, seeds = 2)
        var n = 0; var t3 = 0
        for ((_, ranks) in r) for (k in ranks) { n++; if (k in 0..2) t3++ }
        println("[rare-sample] top3 $t3/$n")
        // 1.6.3 baseline on this sample was well below 60 %; 1.6.4 is expected above 65 %.
        assertTrue("rare sample top3 $t3/$n", t3 >= n * 0.60)
    }
}
