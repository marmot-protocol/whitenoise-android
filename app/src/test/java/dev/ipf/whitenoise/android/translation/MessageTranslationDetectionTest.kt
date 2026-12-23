package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MessageTranslationDetectionTest {
    private val source = TranslationSource("message", "original", "de")

    /** One message without a detectable language is skipped quietly, and the messages around it are translated. */
    @Test
    fun undetectableMessageIsSkippedOnceWithoutPausingTheChat() =
        runTest {
            val requested = mutableListOf<String>()
            val session = detectingSession(backgroundScope, requested)
            val messages =
                listOf("first message", "👍", "12:30", "last message").map { source.copy(messageId = it, text = it) }

            repeat(3) {
                messages.forEach { session.request(it, automatic = true) }
                runCurrent()
            }

            assertEquals(messages.map { it.text }, requested)
            val translated = session.renditions.keys.map { it.text }
            assertEquals(setOf("first message", "last message"), translated.toSet())
            assertNull(session.failure)
        }

    /** Scrolling the skipped message away does not ask again, while an edit or a cleared session does. */
    @Test
    fun undetectableMessageIsAskedAgainOnlyAfterAnEditOrAReset() =
        runTest {
            val requested = mutableListOf<String>()
            val session = detectingSession(backgroundScope, requested)
            val emoji = source.copy(text = "👍")
            session.request(emoji, automatic = true)
            runCurrent()

            session.remove(emoji)
            session.request(emoji, automatic = true)
            runCurrent()
            assertEquals(listOf("👍"), requested)

            session.request(emoji.copy(text = "🎉", revision = "edited"), automatic = true)
            runCurrent()
            assertEquals(listOf("👍", "🎉"), requested)

            session.clear()
            session.request(emoji, automatic = true)
            runCurrent()
            assertEquals(listOf("👍", "🎉", "👍"), requested)
        }

    /** The skipped message is remembered without its text, which may belong to a message that has since expired. */
    @Test
    fun undetectableMessageIsRememberedWithoutItsText() =
        runTest {
            val requested = mutableListOf<String>()
            val session = detectingSession(backgroundScope, requested)
            val emoji = source.copy(text = "👍")
            session.translateMessage(emoji)
            runCurrent()
            session.remove(emoji)
            session.retry()

            session.request(emoji.copy(text = "🎉"), automatic = true)
            runCurrent()
            assertEquals("the message, revision and target identify it", listOf("👍"), requested)

            session.request(emoji.copy(target = "fr"), automatic = true)
            runCurrent()
            assertEquals("another target asks again", listOf("👍", "👍"), requested)
        }

    /** Tapping Translate on the skipped message tries again and says why it failed, and the chat keeps translating. */
    @Test
    fun explicitTranslateOfAnUndetectableMessageReportsItWithoutPausingTheChat() =
        runTest {
            val requested = mutableListOf<String>()
            val session = detectingSession(backgroundScope, requested)
            val emoji = source.copy(text = "👍")
            session.request(emoji, automatic = true)
            runCurrent()

            session.translateMessage(emoji)
            runCurrent()
            assertEquals(TranslationFailure.DETECTION, session.failure)

            val next = source.copy(messageId = "next", text = "next message")
            listOf(emoji, next).forEach { session.request(it, automatic = true) }
            runCurrent()
            assertEquals(listOf("👍", "👍", "next message"), requested)
            assertEquals("translated", session.renditions[next]?.text)
        }

    /** A tap during the automatic attempt belongs to the reader, so its failure is shown and not swallowed. */
    @Test
    fun tapDuringTheAutomaticAttemptStillReportsTheUndetectableMessage() =
        runTest {
            val answer = CompletableDeferred<String>()
            val session = translationTestSession(backgroundScope) { answer.await() }
            session.request(source, automatic = true)
            runCurrent()
            session.translateMessage(source)
            answer.completeExceptionally(TranslationException(TranslationFailure.DETECTION))
            runCurrent()
            assertEquals(TranslationFailure.DETECTION, session.failure)
        }

    /** A cancelled manual request cannot make an automatic request on the returning row show an error. */
    @Test
    fun returningRowDoesNotInheritTheCancelledManualRequest() =
        runTest {
            val first = CompletableDeferred<String>()
            var requests = 0
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    if (requests == 1) first.await() else throw TranslationException(TranslationFailure.DETECTION)
                }
            session.request(source, automatic = true)
            runCurrent()
            session.translateMessage(source)
            session.rowExited(source)
            assertFalse(source in session.pendingSources)

            session.request(source, automatic = true)
            runCurrent()
            assertEquals(2, requests)
            assertNull(session.failure)
        }

    /** A tapped message without a detectable language cannot lift the pause a broken translator caused. */
    @Test
    fun undetectableMessageKeepsThePauseOfABrokenTranslator() =
        runTest {
            val tapped = CompletableDeferred<String>()
            var requests = 0
            val session =
                translationTestSession(backgroundScope) {
                    requests += 1
                    if (requests == 1) tapped.await() else throw TranslationException(TranslationFailure.SERVICE_DIED)
                }
            session.request(source)
            session.request(source.copy(messageId = "automatic"), automatic = true)
            runCurrent()
            assertEquals(TranslationFailure.SERVICE_DIED, session.failure)

            tapped.completeExceptionally(TranslationException(TranslationFailure.DETECTION))
            runCurrent()
            assertEquals(TranslationFailure.SERVICE_DIED, session.failure)
            session.request(source.copy(messageId = "later"), automatic = true)
            runCurrent()
            assertEquals(2, requests)
        }

    /** A session whose translator, like the offline engine, recognises no language in text without words. */
    private fun detectingSession(
        scope: CoroutineScope,
        requested: MutableList<String>,
    ): ConversationTranslationSession =
        translationTestSession(scope) { text ->
            requested += text
            if (text.endsWith("message")) {
                "translated"
            } else {
                throw TranslationException(TranslationFailure.DETECTION)
            }
        }
}
