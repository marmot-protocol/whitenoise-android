package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.ui.MARKDOWN_SPEAKABLE_MAX_LENGTH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Long runs of numbers, words, code literals and diagram labels read aloud without exhausting a thread's stack. */
class SpeechLongRunTest {
    private val ctx = SpeechContext(Locale.US)

    /** Verifies number, currency, unit, version and word runs at the speakable cap read as written on a 1 MiB stack. */
    @Test
    fun longProseRunsAtTheSpeakableCapReadAsWritten() {
        val misread =
            onAndroidThreadStack {
                proseRuns().mapNotNull { (shape, source) ->
                    runCatching { SpokenForms.verbalize(source, CORPUS_LEAF_ID, ctx) }.fold(
                        onSuccess = { verbalized ->
                            val identity = verbalized.identitySourceOffsets(CORPUS_LEAF_ID)
                            "$shape: misread".takeIf { verbalized.text != source || identity.size != source.length }
                        },
                        onFailure = { failure -> "$shape: ${failure.javaClass.simpleName}" },
                    )
                }
            }
        assertEquals("long runs not read as written", emptyList<String>(), misread)
    }

    /** Verifies long code literal runs narrate and long label and arrow runs parse as diagrams on a 1 MiB stack. */
    @Test
    fun longCodeAndDiagramRunsAtTheSpeakableCapComplete() {
        onAndroidThreadStack {
            for (source in listOf(capped("1", "_1"), capped("0x1", "_f"), capped("0b1", "_1"))) {
                val narrated = CodeSpeech.narrate(source, CORPUS_LEAF_ID, "kotlin", SpeechRole.CodeBlock, ctx)
                assertTrue(narrated.text.isNotEmpty())
            }
            assertTrue(DiagramSpeech.recognizes(capped("a", " -> a")))
            assertTrue(DiagramSpeech.recognizes(capped("a", " a") + " -> b"))
            val chain = capped("a", "→a")
            val arrows = DiagramSpeech.narrate(chain, CORPUS_LEAF_ID, null, ctx)
            assertEquals(chain.count { it == '→' }, arrows.relations.size)
        }
    }

    /** Verifies a 16x longer digit list, hex literal and arrow chain take near 16x as long to read, not more. */
    @Test
    fun longRunsVerbalizeInLinearTime() {
        val read = { length: Int ->
            SpokenForms.verbalize(run("1", ",1", length), CORPUS_LEAF_ID, ctx)
            CodeSpeech.narrate(run("0x1", "_f", length), CORPUS_LEAF_ID, "kotlin", SpeechRole.CodeBlock, ctx)
            DiagramSpeech.narrate(run("a", " -> a", length), CORPUS_LEAF_ID, null, ctx)
        }
        val growth =
            onAndroidThreadStack {
                val shortNanos = fastestNanos(SHORT_RUN_REPEATS) { read(SHORT_RUN_CHARS) }
                val longNanos = fastestNanos(LONG_RUN_REPEATS) { read(LONG_RUN_CHARS) }
                longNanos.toDouble() / shortNanos
            }
        val ratio = LONG_RUN_CHARS / SHORT_RUN_CHARS
        assertTrue(
            "a ${ratio}x longer run took ${"%.1f".format(growth)}x as long; linear growth stays near ${ratio}x",
            growth < MAX_LINEAR_GROWTH,
        )
    }

    /** Prose shapes that each repeat one separated number or word part up to the speakable cap. */
    private fun proseRuns(): List<Pair<String, String>> =
        listOf(
            "digit list" to capped("1", ",1"),
            "dotted digits" to capped("1", ".1"),
            "signed digit list" to capped("−1", ",1"),
            "currency amount" to capped("$1", ",1"),
            "scaled currency" to capped("$1", ",1") + "k",
            "currency code" to capped("1", ",1") + " USD",
            "measurement" to capped("1", ",1") + "km",
            "measurement range" to capped("1-1", ",1") + "km",
            "percentage" to capped("1", ",1") + "%",
            "version" to capped("v1", ".1"),
            "apostrophe word" to capped("a", "'a"),
        )

    /** [prefix] followed by [unit] repeated until the run fills the speakable cap. */
    private fun capped(
        prefix: String,
        unit: String,
    ): String = run(prefix, unit, MARKDOWN_SPEAKABLE_MAX_LENGTH - SUFFIX_ROOM)

    /** [prefix] followed by [unit] repeated until the run is about [length] characters long. */
    private fun run(
        prefix: String,
        unit: String,
        length: Int,
    ): String = prefix + unit.repeat((length - prefix.length) / unit.length)

    /** Runs [block] on a thread with a 1 MiB stack, a background thread's usual size, whatever the runner uses. */
    private fun <T> onAndroidThreadStack(block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(block) }, "speech-long-run", ANDROID_THREAD_STACK_BYTES)
        thread.start()
        thread.join()
        return checkNotNull(result).getOrThrow()
    }

    /** Runs [block] [repeats] times and returns the fastest run, which discards warm-up and pauses. */
    private fun fastestNanos(
        repeats: Int,
        block: () -> Unit,
    ): Long =
        (1..repeats).minOf {
            val started = System.nanoTime()
            block()
            System.nanoTime() - started
        }

    private companion object {
        const val ANDROID_THREAD_STACK_BYTES = 1L shl 20

        // Room for the suffix some shapes add after the repeated run.
        const val SUFFIX_ROOM = 8
        const val SHORT_RUN_CHARS = 1_000
        const val LONG_RUN_CHARS = 16_000
        const val SHORT_RUN_REPEATS = 5
        const val LONG_RUN_REPEATS = 3

        // A 16x longer run: linear scanning measures about 16x, a quadratic scan over 200x.
        const val MAX_LINEAR_GROWTH = 64.0
    }
}
