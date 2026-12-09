package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtectedTranslationSpansTest {
    private val npub = "npub1" + "q".repeat(58)

    private fun run(
        text: String,
        engine: (String) -> String,
    ) = runBlocking { translateKeepingProtectedSpans(text) { engine(it) } }

    @Test
    fun mentionSurvivesAnEngineThatReordersAroundIt() {
        val out =
            run("Hello @$npub, how are you?") {
                "Bonjour ${it.substringAfter("Hello ").substringBefore(",")}, ça va ?"
            }
        assertEquals("Bonjour @$npub, ça va ?", out)
    }

    @Test
    fun mangledPlaceholderFallsBackToPieceByPiece() {
        val calls = mutableListOf<String>()
        val out =
            run("Hi nostr:$npub bye") {
                calls += it
                if (it.contains("ZQ")) "Hola" else it.uppercase()
            }
        assertEquals("HI nostr:$npub BYE", out)
        assertEquals(listOf("Hi ZQ0Z bye", "Hi", "bye"), calls)
    }

    @Test
    fun urlsCodeAndShortcodesAreKept() {
        val text = "see https://example.com/a?b=1 and `code` :party_blob:"
        assertEquals(text, run(text) { it })
    }

    @Test
    fun onlyAMentionNeedsNoEngine() {
        assertEquals("@$npub", run("@$npub") { error("engine called") })
    }

    @Test
    fun plainTextIsPassedThrough() {
        assertEquals("X", run("plain") { "X" })
    }
}
