package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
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

    @Test
    fun disappearingMessagesOwnSendsAndReadOnlyAreNotAutomaticallyEligible() {
        val ordinary = timelineMessage("ordinary", "Bonjour le monde")
        assertTrue(messageBubbleAutomaticTranslationEligible(ordinary, mine = false, readOnly = false))
        assertFalse(messageBubbleAutomaticTranslationEligible(ordinary, mine = true, readOnly = false))
        assertFalse(messageBubbleAutomaticTranslationEligible(ordinary, mine = false, readOnly = true))

        val zeroRetention = timelineMessage("zero", "Bonjour", retentionSeconds = 0uL, retentionExpiresAt = 0uL)
        assertTrue(messageBubbleAutomaticTranslationEligible(zeroRetention, mine = false, readOnly = false))

        val expiringRecord = timelineMessage("expiring", "Ephemeral", retentionExpiresAt = 1_800_000_000uL)
        assertFalse(messageBubbleAutomaticTranslationEligible(expiringRecord, mine = false, readOnly = false))

        val unreadDisappearing = timelineMessage("unread-ephemeral", "Ephemeral", retentionSeconds = 300uL)
        assertFalse(messageBubbleAutomaticTranslationEligible(unreadDisappearing, mine = false, readOnly = false))

        val sendSnapshotDisappearing =
            ordinary.copy(id = "snapshot", retentionAtSendSeconds = 60uL)
        assertFalse(messageBubbleAutomaticTranslationEligible(sendSnapshotDisappearing, mine = false, readOnly = false))

        val projectedOnlyDisappearing =
            ordinary.copy(
                id = "projected-only",
                projected = ordinary.projected?.copy(retentionSeconds = 120uL),
            )
        assertFalse(
            messageBubbleAutomaticTranslationEligible(projectedOnlyDisappearing, mine = false, readOnly = false),
        )
    }

    @Test
    fun disappearingMessageSkipsAutomaticTranslationButAllowsExplicitTap() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = TranslationPreferences(context)
        preferences.setGlobal(enabled = true, target = "en")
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
        try {
            composeRule.setContent {
                val scope = rememberCoroutineScope()
                session = remember { ConversationTranslationSession(scope, { engine }, { true }) }
                CompositionLocalProvider(
                    LocalConversationTranslation provides session,
                    LocalTranslationPreferences provides preferences,
                ) {
                    rememberMessageTranslationSource(
                        messageId = ordinary.record.messageIdHex,
                        text = ordinary.record.plaintext,
                        account = "acct",
                        group = "group",
                        automaticEligible =
                            messageBubbleAutomaticTranslationEligible(ordinary, mine = false, readOnly = false),
                    )
                    disappearingSource =
                        rememberMessageTranslationSource(
                            messageId = disappearing.record.messageIdHex,
                            text = disappearing.record.plaintext,
                            account = "acct",
                            group = "group",
                            automaticEligible =
                                messageBubbleAutomaticTranslationEligible(
                                    disappearing,
                                    mine = false,
                                    readOnly = false,
                                ),
                        )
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
        } finally {
            preferences.close()
        }
    }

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
