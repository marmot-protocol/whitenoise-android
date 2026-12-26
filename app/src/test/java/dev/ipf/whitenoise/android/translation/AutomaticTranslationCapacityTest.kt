package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Automatic translation of more parts than the conversation keeps. Every request is counted through the effect a
 * bubble runs, and each check drains the scheduler first, so a result that evicts another one and a row that asks for
 * it again would show up as a growing count.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AutomaticTranslationCapacityTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val requested = mutableListOf<String>()
    private val recordings = mutableStateMapOf<String, Int>()

    /** Transcripts that differ from the generated ones, by attachment key. */
    private val transcripts = mutableStateMapOf<String, String>()
    private val onScreen = mutableStateListOf<String>()
    private val sources = mutableMapOf<String, List<TranslationSource>>()
    private lateinit var session: ConversationTranslationSession

    /** A caption and 64 transcripts are one part more than fits, so the last one stays in its own language. */
    @Test
    fun aMessageWithMorePartsThanTheCacheTranslatesWhatItCanKeepOnce() {
        show("message" to 64)
        assertSettled("message: ${CACHE - 1} transcripts and the caption" to CACHE)
        assertEquals(emptyList<String>(), requested.filter { it == "message recording 63" })
        assertShown("message", CACHE)

        composeRule.runOnIdle { session.translateMessage(sources.getValue("message")) }
        assertSettled("a tap finds every part it can keep" to CACHE)
    }

    /** A blank or oversized transcript takes no place, so every other part of a full message is still translated. */
    @Test
    fun transcriptsThatCannotBeTranslatedLeaveTheirPlaceToLaterOnes() {
        transcripts["message#0#1"] = "x".repeat(MAX_TRANSLATION_TEXT + 1)
        transcripts["message#30#1"] = " "
        show("message" to 64)
        assertSettled("the caption and the 62 usable transcripts" to CACHE - 1)
        assertEquals(1, requested.count { it == "message recording 63" })
        assertShown("message", CACHE - 1)
        composeRule.runOnIdle { session.translateMessage(sources.getValue("message")) }
        assertSettled("a tap finds nothing else to translate" to CACHE - 1)

        composeRule.runOnIdle { transcripts["message#0#1"] = "message recording 0" }
        assertSettled("the first transcript is usable now and fills the last place" to CACHE)
        assertShown("message", CACHE)

        composeRule.runOnIdle { transcripts["message#30#1"] = "message recording 30" }
        assertSettled("one more usable transcript is asked for once" to CACHE + 1)
        assertShown("message", CACHE)
        composeRule.runOnIdle { assertEquals("the limit stays", CACHE, sources.getValue("message").size) }
    }

    /** A transcript that becomes usable before the others neither cancels their requests nor asks for them again. */
    @Test
    fun aTranscriptThatBecomesUsableLaterLeavesTheOthersAlone() {
        val gate = CompletableDeferred<Unit>()
        transcripts["message#0#1"] = ""
        show("message" to 3) { gate.await() }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(listOf("message caption", "message recording 1"), requested)
            transcripts["message#0#1"] = "message recording 0"
        }
        composeRule.waitForIdle()
        gate.complete(Unit)
        assertSettled("each part is asked for once" to 4)
        assertEquals("no part is asked for twice", requested.distinct(), requested)
        assertShown("message", 4)
    }

    /** Messages are admitted whole while their parts fit, and the next one starts when a message leaves the screen. */
    @Test
    fun visibleMessagesWithMorePartsThanTheCacheWaitForRoom() {
        show("first" to 39, "second" to 29, "third" to 9)
        assertSettled("40 parts leave room for 10 more, not for 30" to 40 + 10)
        assertShown("first", 40)
        assertShown("second", 0)
        assertShown("third", 10)

        composeRule.runOnIdle { onScreen.remove("first") }
        assertSettled("the second message starts once the first is off screen" to 40 + 10 + 30)
        assertShown("second", 30)
        assertShown("third", 10)

        composeRule.runOnIdle { onScreen.add("first") }
        composeRule.waitForIdle()
        val keptOfFirst = composeRule.runOnIdle { sources.getValue("first").count { it in session.renditions } }
        assertEquals("the older results stayed while there was room", CACHE - 40, keptOfFirst)
        assertSettled("a returning message does not take the place of one on screen" to 40 + 10 + 30)
        assertShown("second", 30)
    }

    /** What the reader asks for is always translated, and the row that makes room does not ask again. */
    @Test
    fun aTapInAFullCacheStartsNoSecondRound() {
        show("first" to 39, "second" to 23, "tapped" to 1)
        assertSettled("the first two messages fill the cache" to CACHE)
        assertShown("tapped", 0)

        composeRule.runOnIdle { session.translateMessage(sources.getValue("tapped")) }
        assertSettled("only the tapped message's two parts are added" to CACHE + 2)
        assertShown("tapped", 2)
        composeRule.runOnIdle { assertEquals(CACHE, session.renditions.size) }
    }

    /** Late automatic results never replace a translation on screen, and parts that lost their room are not asked. */
    @Test
    fun aReturningMessageKeepsItsTranslationsWhileOtherWorkFinishes() {
        var gate: CompletableDeferred<Unit>? = null
        show("first" to 39, "second" to 29, "third" to 9) { gate?.await() }
        assertSettled("the first and the third message fit" to 40 + 10)

        gate = CompletableDeferred()
        composeRule.runOnIdle { onScreen.remove("first") }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals("the queue holds 15 of the second message's 30 parts", 15, session.pendingSources.size)
            onScreen.add("first")
        }
        composeRule.waitForIdle()
        gate.complete(Unit)
        assertSettled("only the parts that were already queued are finished" to 40 + 10 + 15)
        assertShown("first", 40)
        assertShown("third", 10)
        assertShown("second", CACHE - 40 - 10)
    }

    /** Queued parts of an admitted message keep their room, also when its last transcript arrives late. */
    @Test
    fun queuedPartsOfAnAdmittedMessageKeepTheirRoom() {
        val replies = Channel<Unit>(Channel.UNLIMITED)
        show("first" to 38, "second" to 29) { replies.receiveCatching() }
        repeat(5) { replies.trySend(Unit) }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals("the queue holds 15 of the 39 parts", 15, session.pendingSources.size)
            assertEquals(setOf("first"), session.trackedSources.mapTo(mutableSetOf()) { it.messageId })
            recordings["first"] = 39
        }
        composeRule.waitForIdle()
        replies.close()
        assertSettled("the first message is translated whole and the second waits" to 40)
        assertShown("first", 40)
        assertShown("second", 0)
    }

    /**
     * Shows messages with a caption and their finished transcripts under automatic translation. A runaway request
     * loop stops at [RUNAWAY] requests, so it fails the count instead of hanging the test.
     */
    private fun show(
        vararg messages: Pair<String, Int>,
        beforeReply: suspend () -> Unit = {},
    ) {
        recordings += messages
        onScreen += messages.map { it.first }
        val engine =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("local", "verified", 1)
                override val trust = TranslationTrust.LOCAL

                /** Counts the request, then marks the text instead of translating it. */
                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String {
                    if (requested.size >= RUNAWAY) awaitCancellation()
                    requested += text
                    beforeReply()
                    return "EN:$text"
                }
            }
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            session =
                remember {
                    ConversationTranslationSession(
                        scope,
                        { engine },
                        { true },
                        incomingChoice = { TranslationChoice(enabled = true, target = "en") },
                    )
                }
            CompositionLocalProvider(LocalConversationTranslation provides session) {
                onScreen.forEach { id ->
                    key(id) {
                        sources[id] =
                            rememberMessageTranslationSources(
                                messageId = id,
                                text = "$id caption",
                                account = "acct",
                                group = "group",
                                automaticEligible = true,
                                transcripts = transcriptsOf(id),
                            )
                    }
                }
            }
        }
    }

    /** The finished transcripts of message [id] by attachment key, in the order of its recordings. */
    private fun transcriptsOf(id: String): Map<String, String> =
        List(recordings.getValue(id)) { "$id#$it#1" }
            .withIndex()
            .associate { (index, key) -> key to (transcripts[key] ?: "$id recording $index") }

    /** Drains all work twice and expects the same request count each time, with nothing left to do. */
    private fun assertSettled(expected: Pair<String, Int>) {
        val (reason, count) = expected
        repeat(2) {
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                assertEquals(reason, count, requested.size)
                assertTrue("$reason: nothing is pending", session.pendingSources.isEmpty())
            }
            composeRule.mainClock.advanceTimeBy(60_000L)
        }
    }

    /** The number of parts of message [id] that show a translation now. */
    private fun assertShown(
        id: String,
        parts: Int,
    ) {
        composeRule.runOnIdle {
            val shown = sources.getValue(id)
            val body = if (session.shownBodyTranslation(shown) == null) 0 else 1
            assertEquals(id, parts, body + session.translatedTranscripts(shown).size)
        }
    }

    private companion object {
        const val CACHE = 64
        const val RUNAWAY = 500
    }
}
