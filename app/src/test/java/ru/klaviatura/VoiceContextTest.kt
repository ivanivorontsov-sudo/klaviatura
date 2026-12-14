package ru.klaviatura

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.klaviatura.voice.VoiceContext
import ru.klaviatura.voice.VoiceText

/** The dictated word before the one just heard is rewritten when the pair is illogical. */
class VoiceContextTest {
    private fun words(text: String) = VoiceContext.revise(text.split(' '), "ru").joinToString(" ")
    private fun en(text: String) = VoiceContext.revise(text.split(' '), "en").joinToString(" ")

    @Test fun russianPhraseJoinsTheIllogicalPreviousWord() {
        assertEquals("в течение дня", words("в течении дня"))
        assertEquals("в течении реки", words("в течении реки"))
        assertEquals("из-за дождя", words("из за дождя"))
        assertEquals("чтобы ты пришёл", words("что бы ты пришёл"))
        assertEquals("что бы это ни было", words("что бы это ни было"))
        assertEquals("по этому поводу", words("по этому поводу"))
        assertEquals("поэтому я пришёл", words("по этому я пришёл"))
        assertEquals("по моему мнению", words("по моему мнению"))
        assertEquals("по-моему это так", words("по моему это так"))
        assertEquals("сегодня вечером", words("сего дня вечером"))
        assertEquals("в общем понял", words("вообщем понял"))
        assertEquals("купил молоко", words("купил малако"))
        assertEquals("привет как дела", words("привет как дела"))
    }

    @Test fun englishNeighborRewritesThePreviousWord() {
        assertEquals("they're going home", en("their going home"))
        assertEquals("they're going home", en("there going home"))
        assertEquals("their house", en("there house"))
        assertEquals("their own house", en("their own house"))
        assertEquals("there is a house", en("their is a house"))
        assertEquals("you're welcome", en("your welcome"))
        assertEquals("your own car", en("your own car"))
        assertEquals("it's a test", en("its a test"))
        assertEquals("its own name", en("it's own name"))
        assertEquals("let's go", en("lets go"))
        assertEquals("she lets him go", en("she lets him go"))
        assertEquals("I can't", en("I cant"))
    }

    @Test fun unknownWordFollowsTheBigramInsteadOfStaying() {
        val knowledge = object : VoiceContext.Knowledge {
            private val lex = setOf("дела", "как", "хорошо", "молоко", "дома")
            private val bi = mapOf("как|дела" to 0.8, "дела|хорошо" to 0.5, "как|дома" to 0.2)
            override fun known(word: String) = word in lex
            override fun association(left: String?, right: String) = if (left == null) 0.0 else bi["$left|$right"] ?: 0.0
            override fun active() = true
        }
        assertEquals("как дела", VoiceContext.revise(listOf("как", "делла"), "ru", knowledge).joinToString(" "))
        assertEquals("как дела", VoiceContext.revise(listOf("как", "дела"), "ru", knowledge).joinToString(" "))
        assertEquals("как дома", VoiceContext.revise(listOf("как", "дома"), "ru", knowledge).joinToString(" "))
    }

    @Test fun committedPreviousWordIsFixedWhenTheNextPhraseArrives() {
        val time = VoiceContext.previousWordFix("я был в течении", "дня")!!
        assertEquals("течении", time.from)
        assertEquals("течение", time.to)
        assertEquals("дня", time.phrase)
        val merged = VoiceContext.previousWordFix("взял из", "за дождя")!!
        assertEquals("из", merged.from)
        assertEquals("из-за", merged.to)
        assertEquals("дождя", merged.phrase)
        assertNull(VoiceContext.previousWordFix("в течении", "реки"))
        assertNull(VoiceContext.previousWordFix("по", "этому поводу"))
    }

    @Test fun formatStillConvertsSpokenPunctuation() {
        assertEquals("привет, как дела?", VoiceText.format("привет запятая как дела вопросительный знак", "ru", true))
        assertEquals("в течение дня", VoiceText.format("в течении дня", "ru", false, VoiceContext.Knowledge.INACTIVE))
        assertEquals("they're going", VoiceText.format("their going", "en", false, VoiceContext.Knowledge.INACTIVE))
    }
}
