// SPDX-License-Identifier: GPL-3.0-only
package ru.klaviatura.voice

import ru.klaviatura.glide.GlideEngine
import ru.klaviatura.text.Profanity
import java.util.Locale

/**
 * Fixes a dictated word that does not fit the word before or after it.
 *
 * Spoken punctuation only inserts a mark. This layer does the other half of what
 * Gboard does with voice: when the next word makes the previous one illogical
 * («в течении дня», «their going», «из за дождя»), replace that previous word.
 * An unknown token is also rewritten to a one-edit neighbor when the bigram
 * language model strongly prefers the neighbor. A word that is already in the
 * lexicon is left alone unless a high-precision pattern says it is the wrong one.
 */
object VoiceContext {
    interface Knowledge {
        fun known(word: String): Boolean
        /** 0..1 strength of left → right. 0 when the pair was never seen. */
        fun association(left: String?, right: String): Double
        fun active(): Boolean
        companion object {
            val INACTIVE: Knowledge = object : Knowledge {
                override fun known(word: String) = false
                override fun association(left: String?, right: String) = 0.0
                override fun active() = false
            }
        }
    }

    /** [from] is the exact word already in the field; [phrase] is what should be inserted after it. */
    data class PreviousFix(val from: String, val to: String, val phrase: String)

    fun engineKnowledge(): Knowledge = try {
        GlideEngine.voiceKnowledge()
    } catch (_: Throwable) {
        Knowledge.INACTIVE
    }

    fun revise(words: List<String>, lang: String = "ru", knowledge: Knowledge = engineKnowledge()): List<String> {
        val out = ArrayList<String>(words.size + 2)
        var i = 0
        while (i < words.size) {
            val glue = if (isCyrillicLang(lang)) tryGlue(words, i) else null
            if (glue != null) {
                out.addAll(glue.tokens)
                i += glue.consumed
                continue
            }
            val prev = out.lastOrNull { it.any { ch -> ch.isLetter() } }
            out.addAll(fixToken(words[i], prev, words.getOrNull(i + 1), lang, knowledge))
            i++
        }
        return out
    }

    /**
     * The phrase is about to be committed. If its first word shows that the word
     * already in the field is the wrong one, return that replacement.
     * [phrase] may drop words that were merged into the replacement («из» + «за дождя»).
     */
    @JvmOverloads
    fun previousWordFix(committedBefore: String, phrase: String, knowledge: Knowledge = engineKnowledge()): PreviousFix? {
        val prevWords = trailingWords(committedBefore, 4)
        if (prevWords.isEmpty() || phrase.isBlank()) return null
        val incoming = phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (incoming.isEmpty()) return null
        val lang = guessLang(prevWords + incoming)
        val last = prevWords.last()
        if (isCyrillicLang(lang)) {
            // Include the word before [last] so «по» + «этому поводу» is seen as one pattern,
            // but the glue itself must start at [last]: only that word is rewritten in the field.
            val head = prevWords.takeLast(2)
            val glueWords = head + incoming
            val glue = tryGlue(glueWords, head.size - 1)
            if (glue != null && glue.consumed >= 2) {
                val rest = incoming.drop(glue.consumed - 1).joinToString(" ")
                val replacement = glue.tokens.joinToString(" ")
                if (replacement != last) return PreviousFix(last, replacement, rest)
            }
        }
        val fixed = fixToken(last, prevWords.dropLast(1).lastOrNull(), incoming.first(), lang, knowledge)
        val joined = fixed.joinToString(" ")
        if (joined == last) return null
        return PreviousFix(last, joined, phrase.trim())
    }

    private class Glue(val tokens: List<String>, val consumed: Int)

    private fun tryGlue(words: List<String>, i: Int): Glue? {
        fun at(j: Int) = words.getOrNull(i + j)?.let { fold(coreOf(it)) }
        val a = at(0) ?: return null
        val b = at(1) ?: return null
        val c = at(2)
        val pair = "$a $b"
        val triple = if (c != null) "$a $b $c" else null
        TRIPLE[triple]?.let { return emit(words, i, 3, it) }
        if (pair == "что бы" && c != null && c in CHTOBY_NEXT) return emit(words, i, 2, "чтобы")
        if (pair == "в место" && c != null && c in VMESTO_NEXT) return emit(words, i, 2, "вместо")
        if (pair == "в ряд" && c == "ли") return emit(words, i, 2, "вряд")
        if (pair == "по тому" && c == "что") return emit(words, i, 2, "потому")
        if (pair == "по этому" && c != null && c in POETOMU_NEXT) return emit(words, i, 2, "поэтому")
        val blocked = BLOCKED[pair]
        if (blocked != null && c != null && c in blocked) return null
        val glued = HYPHEN[pair] ?: return null
        return emit(words, i, 2, glued)
    }

    private fun emit(words: List<String>, i: Int, consumed: Int, replacement: String): Glue {
        val suffix = trailingPunct(words[i + consumed - 1])
        return Glue(splitCased(coreOf(words[i]), replacement, suffix), consumed)
    }

    private fun fixToken(token: String, prev: String?, next: String?, lang: String, knowledge: Knowledge): List<String> {
        if (token.isEmpty() || token.none { it.isLetter() }) return listOf(token)
        val core = coreOf(token)
        if (core.length < 2 || fold(core) in SPOKEN_PUNCT) return listOf(token)
        val folded = fold(core)
        val prevC = prev?.let { fold(coreOf(it)) }?.takeIf { it.any { ch -> ch.isLetter() } }
        val nextC = next?.let { fold(coreOf(it)) }?.takeIf { it.any { ch -> ch.isLetter() } }
        val suffix = trailingPunct(token)
        if (lang == "en") {
            for (swap in SWAPS) {
                if (folded in swap.from && nextC != null && nextC in swap.next)
                    return listOf(matchCase(core, swap.to) + suffix)
            }
            ALWAYS_EN[folded]?.let { return splitCased(core, it, suffix) }
        }
        if (isCyrillicLang(lang)) {
            if (folded == "течении" && (prevC == "в" || prevC == "во") && nextC != null && nextC in TIME_WORDS)
                return listOf(matchCase(core, "течение") + suffix)
            ALWAYS_RU[folded]?.let { return splitCased(core, it, suffix) }
        }
        if (!knowledge.active() || core.length < 4 || prevC == null && nextC == null) return listOf(token)
        if (knowledge.known(folded) || knowledge.known(core.lowercase(Locale.ROOT))) return listOf(token)
        val best = bestEdit(folded, prevC, nextC, knowledge) ?: return listOf(token)
        return listOf(matchCase(core, best) + suffix)
    }

    private fun bestEdit(word: String, prev: String?, next: String?, knowledge: Knowledge): String? {
        val own = contextScore(prev, word, next, knowledge)
        var best: String? = null
        var bestScore = own
        for (cand in edits(word)) {
            if (cand == word || !knowledge.known(cand) || Profanity.blocks(cand)) continue
            val score = contextScore(prev, cand, next, knowledge)
            if (score >= 0.15 && score >= own + 0.12 && score > bestScore) {
                best = cand
                bestScore = score
            }
        }
        return best
    }

    private fun contextScore(prev: String?, word: String, next: String?, knowledge: Knowledge): Double {
        var acc = 0.0
        var weight = 0.0
        if (prev != null) { acc += 0.45 * knowledge.association(prev, word); weight += 0.45 }
        if (next != null) { acc += 0.55 * knowledge.association(word, next); weight += 0.55 }
        return if (weight == 0.0) 0.0 else acc / weight
    }

    private fun edits(word: String): Sequence<String> = sequence {
        val alphabet = if (word.any { it.code in 0x0400..0x04FF }) RU else EN
        val n = word.length
        for (i in 0 until n) {
            if (n > 3) yield(word.removeRange(i, i + 1))
            if (i + 1 < n && word[i] != word[i + 1])
                yield(word.substring(0, i) + word[i + 1] + word[i] + word.substring(i + 2))
            for (ch in alphabet) {
                if (ch != word[i]) yield(word.substring(0, i) + ch + word.substring(i + 1))
                yield(word.substring(0, i) + ch + word.substring(i))
            }
        }
        for (ch in alphabet) yield(word + ch)
    }

    private fun trailingWords(text: String, n: Int): List<String> {
        val trimmed = text.trimEnd()
        val all = WORD.findAll(trimmed).toList()
        if (all.isEmpty() || all.last().range.last != trimmed.lastIndex) return emptyList()
        return all.takeLast(n).map { it.value }
    }

    private fun splitCased(sourceCore: String, replacement: String, suffix: String): List<String> {
        val parts = matchCase(sourceCore, replacement).split(' ')
        return parts.mapIndexed { idx, part -> if (idx == parts.lastIndex) part + suffix else part }
    }

    private fun matchCase(source: String, replacement: String): String {
        val letters = source.filter { it.isLetter() }
        if (letters.isNotEmpty() && letters.all { it.isUpperCase() }) return replacement.uppercase(Locale.ROOT)
        if (source.firstOrNull()?.isUpperCase() == true)
            return replacement.replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it }
        return replacement
    }

    private fun coreOf(token: String): String {
        var start = 0
        var end = token.length
        while (start < end && !token[start].isLetter()) start++
        while (end > start && !token[end - 1].isLetter()) end--
        return if (start < end) token.substring(start, end) else token
    }

    private fun trailingPunct(token: String): String {
        val core = coreOf(token)
        val at = token.lastIndexOf(core)
        return if (at < 0) "" else token.substring(at + core.length)
    }

    private fun fold(word: String) = word.lowercase(Locale.ROOT).replace('ё', 'е')

    private fun isCyrillicLang(lang: String) = lang.substringBefore('-') in setOf("ru", "uk", "be", "bg", "sr")

    private fun guessLang(words: List<String>): String {
        var cyr = 0
        var lat = 0
        for (word in words) for (ch in word) {
            if (ch.code in 0x0400..0x04FF) cyr++ else if (ch in 'A'..'Z' || ch in 'a'..'z') lat++
        }
        return if (cyr >= lat) "ru" else "en"
    }

    private data class Swap(val from: Set<String>, val next: Set<String>, val to: String)

    private val RU = "абвгдежзийклмнопрстуфхцчшщъыьэюя"
    private val EN = "abcdefghijklmnopqrstuvwxyz"
    private val WORD = Regex("[\\p{L}\\p{M}'’ёЁ-]+")
    private val SPOKEN_PUNCT = setOf("точка", "запятая", "двоеточие", "тире", "period", "comma", "colon")

    private val TIME_WORDS = setOf(
        "дня", "день", "недели", "неделю", "месяца", "месяц", "года", "год", "лет", "часов", "часа", "час",
        "минут", "минуты", "минуту", "суток", "времени", "ночи", "утра", "вечера", "квартала", "секунд", "секунды"
    )
    private val CHTOBY_NEXT = setOf(
        "я", "ты", "вы", "он", "она", "мы", "они", "не", "мне", "тебя", "тебе", "вам", "нам", "ему", "ей",
        "им", "нас", "вас", "них", "его", "ее", "её", "меня", "него", "нее", "неё"
    )
    private val VMESTO_NEXT = setOf(
        "этого", "того", "него", "нее", "неё", "меня", "тебя", "нас", "вас", "них", "этой", "этих", "тех", "всех", "себя"
    )
    private val POETOMU_NEXT = setOf(
        "я", "мы", "ты", "вы", "он", "она", "они", "мне", "нам", "нужно", "надо", "можно", "лучше", "стоит",
        "придется", "давай", "если", "сейчас", "уже", "не", "все"
    )
    private val BLOCKED = mapOf(
        "по моему" to setOf("мнению"),
        "по твоему" to setOf("мнению"),
        "по нашему" to setOf("мнению"),
        "по вашему" to setOf("мнению")
    )
    private val TRIPLE = mapOf(
        "как буд то" to "как будто",
        "на конец то" to "наконец-то"
    )
    private val HYPHEN = mapOf(
        "из за" to "из-за",
        "из под" to "из-под",
        "во обще" to "вообще",
        "сего дня" to "сегодня",
        "все таки" to "всё-таки",
        "кое как" to "кое-как",
        "кое что" to "кое-что",
        "кое кто" to "кое-кто",
        "кое где" to "кое-где",
        "кое куда" to "кое-куда",
        "кое кого" to "кое-кого",
        "как нибудь" to "как-нибудь",
        "что нибудь" to "что-нибудь",
        "кто нибудь" to "кто-нибудь",
        "где нибудь" to "где-нибудь",
        "когда нибудь" to "когда-нибудь",
        "куда нибудь" to "куда-нибудь",
        "кто то" to "кто-то",
        "что то" to "что-то",
        "как то" to "как-то",
        "где то" to "где-то",
        "куда то" to "куда-то",
        "когда то" to "когда-то",
        "почему то" to "почему-то",
        "зачем то" to "зачем-то",
        "откуда то" to "откуда-то",
        "какой то" to "какой-то",
        "какая то" to "какая-то",
        "какое то" to "какое-то",
        "какие то" to "какие-то",
        "по моему" to "по-моему",
        "по твоему" to "по-твоему",
        "по нашему" to "по-нашему",
        "по вашему" to "по-вашему"
    )
    private val ALWAYS_RU = mapOf(
        "вообщем" to "в общем",
        "вобщем" to "в общем",
        "изза" to "из-за",
        "изпод" to "из-под",
        "седня" to "сегодня",
        "малако" to "молоко",
        "карова" to "корова",
        "харашо" to "хорошо",
        "здраствуйте" to "здравствуйте",
        "здавствуйте" to "здравствуйте",
        "спосибо" to "спасибо",
        "пажелуйста" to "пожалуйста",
        "пиривет" to "привет",
        "пивет" to "привет",
        "пашел" to "пошёл",
        "пришол" to "пришёл",
        "патому" to "потому",
        "патаму" to "потому",
        "потомучто" to "потому что",
        "врядли" to "вряд ли",
        "какбудто" to "как будто"
    )
    private val ALWAYS_EN = mapOf(
        "youre" to "you're",
        "theyre" to "they're",
        "whats" to "what's",
        "thats" to "that's",
        "dont" to "don't",
        "cant" to "can't",
        "wont" to "won't",
        "isnt" to "isn't",
        "arent" to "aren't",
        "wasnt" to "wasn't",
        "werent" to "weren't",
        "didnt" to "didn't",
        "doesnt" to "doesn't",
        "couldnt" to "couldn't",
        "wouldnt" to "wouldn't",
        "shouldnt" to "shouldn't",
        "im" to "I'm"
    )
    private val GOING = setOf("going", "gonna", "coming", "trying", "doing", "saying", "getting", "looking", "making")
    private val BE = setOf("is", "are", "was", "were")
    private val NOUNS = setOf(
        "house", "home", "car", "name", "own", "family", "team", "company", "work", "room", "phone",
        "idea", "job", "life", "friend", "friends", "kids", "children", "dog", "cat", "parents", "wife", "husband"
    )
    private val SWAPS = listOf(
        Swap(setOf("their", "there"), GOING, "they're"),
        Swap(setOf("their", "they're"), BE, "there"),
        Swap(setOf("there", "they're"), NOUNS, "their"),
        Swap(setOf("your"), setOf("welcome", "going", "gonna", "not", "a", "an"), "you're"),
        Swap(setOf("you're"), NOUNS, "your"),
        Swap(setOf("its"), setOf("a", "an", "the", "not", "going", "been", "just", "time", "ok", "okay"), "it's"),
        Swap(setOf("it's"), setOf("own", "name", "color", "colour", "size", "head", "tail"), "its"),
        Swap(setOf("lets"), setOf("go", "try", "see", "do", "start", "stop", "talk", "be", "get", "make", "just", "wait"), "let's")
    )
}
