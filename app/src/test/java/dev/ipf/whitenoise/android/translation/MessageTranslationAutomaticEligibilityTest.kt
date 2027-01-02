package dev.ipf.whitenoise.android.translation

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleAutomaticTranslationEligible
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MessageTranslationAutomaticEligibilityTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** User and retention restrictions apply even when a chat keeps local actions available. */
    @Test
    fun disappearingMessagesOwnSendsAndRestrictedRowsAreNotAutomaticallyEligible() {
        val ordinary = timelineMessage("ordinary", "Bonjour le monde")
        assertTrue(messageBubbleAutomaticTranslationEligible(ordinary, mine = false, restrictLocalActions = false))
        assertFalse(messageBubbleAutomaticTranslationEligible(ordinary, mine = true, restrictLocalActions = false))
        assertFalse(messageBubbleAutomaticTranslationEligible(ordinary, mine = false, restrictLocalActions = true))

        val zeroRetention = timelineMessage("zero", "Bonjour", retentionSeconds = 0uL, retentionExpiresAt = 0uL)
        assertTrue(automaticallyEligibleIncoming(zeroRetention))

        val expiringRecord = timelineMessage("expiring", "Ephemeral", retentionExpiresAt = 1_800_000_000uL)
        assertFalse(automaticallyEligibleIncoming(expiringRecord))

        val unreadDisappearing = timelineMessage("unread-ephemeral", "Ephemeral", retentionSeconds = 300uL)
        assertFalse(automaticallyEligibleIncoming(unreadDisappearing))

        val sendSnapshotDisappearing =
            ordinary.copy(id = "snapshot", retentionAtSendSeconds = 60uL)
        assertFalse(automaticallyEligibleIncoming(sendSnapshotDisappearing))

        val projectedOnlyDisappearing =
            ordinary.copy(
                id = "projected-only",
                projected = ordinary.projected?.copy(retentionSeconds = 120uL),
            )
        assertFalse(automaticallyEligibleIncoming(projectedOnlyDisappearing))
    }

    /** An explicit request can translate an ephemeral message skipped by the automatic queue. */
    @Test
    fun disappearingMessageSkipsAutomaticTranslationButAllowsExplicitTap() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = TranslationPreferences(context)
        val requestedTexts = mutableListOf<String>()
        val engine =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("local", "verified", 1)
                override val trust = TranslationTrust.LOCAL

                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String {
                    requestedTexts += text
                    return "EN:$text"
                }
            }
        val ordinary = timelineMessage("ordinary", "Bonjour")
        val disappearing = timelineMessage("disappearing", "Secret ephemere", retentionSeconds = 60uL)
        var disappearingSource: TranslationSource? = null
        lateinit var session: ConversationTranslationSession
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
            CompositionLocalProvider(
                LocalConversationTranslation provides session,
                LocalTranslationPreferences provides preferences,
            ) {
                rememberMessageTranslationSources(
                    messageId = ordinary.record.messageIdHex,
                    text = ordinary.record.plaintext,
                    account = "acct",
                    group = "group",
                    automaticEligible = automaticallyEligibleIncoming(ordinary),
                )
                disappearingSource =
                    rememberMessageTranslationSources(
                        messageId = disappearing.record.messageIdHex,
                        text = disappearing.record.plaintext,
                        account = "acct",
                        group = "group",
                        automaticEligible = automaticallyEligibleIncoming(disappearing),
                    ).singleOrNull()
            }
        }
        composeRule.waitForIdle()
        assertEquals(listOf("Bonjour"), requestedTexts)
        val manualSource = requireNotNull(disappearingSource)
        assertNotNull(manualSource)

        composeRule.runOnIdle { session.translateMessage(manualSource) }
        composeRule.waitForIdle()
        assertEquals(listOf("Bonjour", "Secret ephemere"), requestedTexts)
        assertEquals("EN:Secret ephemere", session.renditions[manualSource]?.text)
    }

    /** A saved target the provider cannot use pauses automatic work and rejects a manual tap before binding. */
    @Test
    fun unsupportedSavedTargetKeepsTheOriginalAndNeverAcquiresTheEngine() {
        val choice = TranslationChoice(enabled = true, target = null, unavailableProviderTarget = "ms")
        var engineAcquisitions = 0
        var sources = emptyList<TranslationSource>()
        lateinit var session: ConversationTranslationSession
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            session =
                remember {
                    ConversationTranslationSession(
                        scope,
                        {
                            engineAcquisitions++
                            error("The engine should never receive this request")
                        },
                        { true },
                        incomingChoice = { choice },
                        implicitTarget = { "en" },
                    )
                }
            CompositionLocalProvider(LocalConversationTranslation provides session) {
                sources =
                    rememberMessageTranslationSources(
                        messageId = "message",
                        text = "Bonjour",
                        account = "acct",
                        group = "group",
                        automaticEligible = true,
                    )
            }
        }
        composeRule.runOnIdle {
            assertEquals(TranslationSource("message", "Bonjour", "ms"), sources.single())
            assertEquals(0, engineAcquisitions)
            assertEquals(null, session.failure)
            session.translateMessage(sources)
        }
        composeRule.runOnIdle {
            assertEquals(TranslationFailure.UNSUPPORTED_LANGUAGE, session.failure)
            assertTrue(session.renditions.isEmpty())
            assertEquals(0, engineAcquisitions)
        }
    }

    /** A shown transcript is translated automatically, except for a disappearing voice note, which waits for a tap. */
    @Test
    fun disappearingVoiceNoteSkipsAutomaticTranslationButAllowsExplicitTap() {
        val requested = mutableListOf<String>()
        val ordinary = timelineMessage("ordinary", "")
        val disappearing = timelineMessage("disappearing", "", retentionSeconds = 60uL)
        val transcripts = mapOf(ordinary to "Bonjour", disappearing to "Secret ephemere")
        val sources = mutableMapOf<String, List<TranslationSource>>()
        lateinit var session: ConversationTranslationSession
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            session =
                remember {
                    ConversationTranslationSession(
                        scope,
                        { recordingEngine(requested) },
                        { true },
                        incomingChoice = { TranslationChoice(enabled = true, target = "en") },
                    )
                }
            CompositionLocalProvider(LocalConversationTranslation provides session) {
                transcripts.forEach { (item, transcript) ->
                    sources[item.id] =
                        rememberMessageTranslationSources(
                            messageId = item.record.messageIdHex,
                            text = item.record.plaintext,
                            account = "acct",
                            group = "group",
                            automaticEligible = automaticallyEligibleIncoming(item),
                            transcripts = mapOf("${item.id}#0#1" to transcript),
                        )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(listOf("Bonjour"), requested)

        composeRule.runOnIdle { session.translateMessage(sources.getValue("disappearing")) }
        composeRule.waitForIdle()
        assertEquals(listOf("Bonjour", "Secret ephemere"), requested)
        assertEquals(
            mapOf("disappearing#0#1" to "EN:Secret ephemere"),
            session.translatedTranscripts(sources.getValue("disappearing")),
        )
    }

    /** A trusted local translator that records each text it receives. */
    private fun recordingEngine(requested: MutableList<String>): TranslationEngine =
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("local", "verified", 1)
            override val trust = TranslationTrust.LOCAL

            /** Marks the text instead of translating it. */
            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String {
                requested += text
                return "EN:$text"
            }
        }

    /** A returning translated row uses its existing automatic result and sends no second request. */
    @Test
    fun returningLazyRowShowsItsTranslationWithoutAnotherRequest() {
        assertTranslationSurvivesScrolling(automatic = true)
    }

    /** Manual translation and Show original both survive a real lazy-list disposal. */
    @Test
    fun returningLazyRowKeepsItsManualFallbackAndHiddenChoice() {
        assertTranslationSurvivesScrolling(automatic = false)
    }

    /** Scroll far enough to dispose the first row before asserting its displayed text on return. */
    private fun assertTranslationSurvivesScrolling(automatic: Boolean) {
        var requests = 0
        var disposals = 0
        val engine =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("local", "verified", 1)
                override val trust = TranslationTrust.LOCAL

                /** Return a distinct rendition immediately and count each provider request. */
                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String {
                    requests++
                    return "Translated: $text"
                }
            }
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val session =
                remember {
                    ConversationTranslationSession(
                        scope,
                        { engine },
                        { true },
                        incomingChoice = { TranslationChoice(enabled = automatic, target = "en".takeIf { automatic }) },
                    )
                }
            CompositionLocalProvider(LocalConversationTranslation provides session) {
                LazyColumn(Modifier.height(220.dp).testTag("transcript")) {
                    item(key = "translated") {
                        val text = "Bonjour"
                        val source =
                            rememberMessageTranslationSources(
                                "message",
                                text,
                                "acct",
                                "group",
                                automaticEligible = automatic,
                            ).singleOrNull()
                        DisposableEffect(Unit) { onDispose { disposals++ } }
                        val rendition = session.renditions[source]
                        Text(rendition?.takeIf { it.showTranslation }?.text ?: text, Modifier.height(48.dp))
                        if (!automatic && source != null) {
                            Button(onClick = { session.translateMessage(source) }) { Text("Translate manually") }
                            Button(onClick = { session.toggle(source) }) { Text("Toggle translated text") }
                        }
                    }
                    items(40) { Text("Other message $it", Modifier.height(48.dp)) }
                }
            }
        }
        val transcript = composeRule.onNodeWithTag("transcript")
        val translated = composeRule.onNodeWithText("Translated: Bonjour")
        if (!automatic) composeRule.onNodeWithText("Translate manually").performClick()
        translated.assertIsDisplayed()
        transcript.performScrollToIndex(35)
        composeRule.runOnIdle { assertEquals(1, disposals) }
        transcript.performScrollToIndex(0)
        translated.assertIsDisplayed()
        if (!automatic) assertHiddenTranslationSurvivesScrolling()
        composeRule.runOnIdle { assertEquals(1, requests) }
    }

    /** A hidden rendition can still be shown after its row is recreated, with no second translation request. */
    private fun assertHiddenTranslationSurvivesScrolling() {
        val transcript = composeRule.onNodeWithTag("transcript")
        val toggle = composeRule.onNodeWithText("Toggle translated text")
        toggle.performClick()
        composeRule.onNodeWithText("Bonjour").assertIsDisplayed()
        transcript.performScrollToIndex(35)
        transcript.performScrollToIndex(0)
        composeRule.onNodeWithText("Bonjour").assertIsDisplayed()
        toggle.performClick()
        composeRule.onNodeWithText("Translated: Bonjour").assertIsDisplayed()
    }

    /** Evaluates retention rules for a received message in a chat that allows local actions. */
    private fun automaticallyEligibleIncoming(item: TimelineMessage): Boolean =
        messageBubbleAutomaticTranslationEligible(item, mine = false, restrictLocalActions = false)

    private fun timelineMessage(
        id: String,
        plaintext: String,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
    ): TimelineMessage {
        val projected =
            timelineRecord(
                messageId = id,
                timelineAt = 100uL,
                plaintext = plaintext,
            ).copy(
                retentionSeconds = retentionSeconds,
                retentionExpiresAt = retentionExpiresAt,
            )
        return TimelineMessage(
            id = id,
            record = TimelineProjector.toAppMessageRecord(projected),
            status = MessageStatus.Received,
            projected = projected,
        )
    }
}
