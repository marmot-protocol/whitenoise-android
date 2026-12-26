package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer

/** A chat's names are cleaned, bounded, and sent only to the verified provider that asked for them (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineSpeechPreferredWordsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val providers = OfflineSpeechProviderFixture(context)
    private val otherService = ComponentName("org.other", "org.other.Recognition")
    private var wordReads = 0
    private val platform =
        AndroidConversationDictationPlatform(context) { target ->
            wordReads += 1
            sequenceOf("Ada of ${target.groupIdHex}", "White Noise")
        }

    /** Names keep their order and script, and lose only surrounding noise and later repeats. */
    @Test
    fun usableNamesKeepTheirPriorityAndSpelling() {
        val words = preferredSpeechWords(sequenceOf("  Zoë\t Ünal ", "李小龙", "zoë ünal", "𞤀𞤣𞤢𞤥", "Marmot"), 10)

        assertEquals(listOf("Zoë Ünal", "李小龙", "𞤀𞤣𞤢𞤥", "Marmot"), words)
    }

    /** A hostile or unusable name is dropped alone, so it cannot reach the model or remove its neighbours. */
    @Test
    fun unusableNamesAreDroppedAlone() {
        val hostile =
            sequenceOf("", "   ", "🎉🎉", "<|startoftranscript|>", "a\u0000b", "lone \uD800", "x".repeat(81), "Grace")

        assertEquals(listOf("Grace"), preferredSpeechWords(hostile, 10))
        assertEquals(listOf("x".repeat(80)), preferredSpeechWords(sequenceOf("x".repeat(80)), 10))
    }

    /** The smallest of the declared count, this app's count and its byte budget ends the list. */
    @Test
    fun theListStopsAtEveryBound() {
        val names = generateSequence(1) { it + 1 }.map { "Name $it" }
        val wide = generateSequence(1) { it + 1 }.map { "字".repeat(70) + it }

        assertEquals(listOf("Name 1", "Name 2"), preferredSpeechWords(names, 2))
        assertEquals(MAX_PREFERRED_WORDS, preferredSpeechWords(names, 1_000).size)
        assertTrue(preferredSpeechWords(names, 0).isEmpty())
        assertTrue(preferredSpeechWords(names, -1).isEmpty())
        val bounded = preferredSpeechWords(wide, 1_000)
        assertTrue(bounded.isNotEmpty())
        assertTrue(bounded.sumOf { it.toByteArray().size } <= MAX_PREFERRED_WORDS_UTF8_BYTES)
    }

    /** A huge group of unusable names cannot make a request scan its whole roster. */
    @Test
    fun scanningStopsBeforeTheWholeRosterIsRead() {
        var read = 0
        val roster = generateSequence { "🎉" }.take(100_000).onEach { read += 1 }

        assertTrue(preferredSpeechWords(roster, 10).isEmpty())
        assertTrue("read $read names", read <= 512)
    }

    /** The verified provider gets the target chat's words with the request, up to the count it declares. */
    @Test
    fun theVerifiedProviderReceivesOnlyWhatItDeclares() {
        providers.installOffline(preferredWordsMax = 1)

        assertEquals(listOf("Ada of group"), requestWords())
    }

    /** A verified build that declares no support, or a zero count, gets a request without the extra. */
    @Test
    fun aBuildWithoutTheCapabilityReceivesNoWords() {
        for (declared in listOf(null, 0, -5)) {
            providers.installOffline(preferredWordsMax = declared)

            assertEquals("declared $declared", null, requestWords())
        }
    }

    /** Another speech app never receives names, even when it copies the capability. */
    @Test
    fun anotherProviderNeverReceivesNames() {
        val capability =
            Bundle().apply { putInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_PREFERRED_WORDS, 1_000) }
        providers.install(otherService, capabilities = capability)

        assertEquals(null, requestWords())
        assertEquals("names are not even read for it", 0, wordReads)
    }

    /** The shared request that probes, readiness checks and provider windows use stays free of names. */
    @Test
    fun requestsThatAreNotVerifiedSessionsStayClean() {
        providers.install(otherService)
        assertTrue(platform.recognitionConfigured())

        val shared: List<Intent> =
            listOf(
                conversationDictationRecognitionIntent(),
                conversationDictationRecognitionActivityIntent(),
            )
        shared.forEach { assertFalse(it.hasExtra(EXTRA_PREFERRED_WORDS)) }
        platform.probeCallerAudioSupport {}
        shadowOf(context.mainLooper).idle()
        val probe = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertFalse(checkNotNull(shadowOf(probe).lastRecognizerIntent).hasExtra(EXTRA_PREFERRED_WORDS))
    }

    /** Starts one real platform session for the installed provider and returns the words its request carried. */
    private fun requestWords(): List<String>? {
        assertTrue(platform.recognitionConfigured())
        val session = platform.createSession(offlineSpeechTarget(), QuietRecognitionListener)
        session.start()
        shadowOf(context.mainLooper).idle()
        val recognizer: SpeechRecognizer = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        val request = checkNotNull(shadowOf(recognizer).lastRecognizerIntent)
        session.destroy()
        return request.getStringArrayListExtra(EXTRA_PREFERRED_WORDS)
    }
}
