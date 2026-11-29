package dev.ipf.whitenoise.android.translation

import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReplyLanguageRouteWiringTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The mounted conversation translation route, not a hand call, retires the language of an edited reply. */
    @Test
    fun conversationRouteRetiresTheRetainedReplyLanguageWhenTheTimelineEditsTheReply() {
        val reply = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 10uL, plaintext = "fr")
        val group = conversationTimelineTestGroup()
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
        val appState = conversationTimelineTestAppState(subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = notificationChatListRow(),
                accountRefOverride = ConversationTimelineTestIds.ACCOUNT_REF,
                startOnConstruction = false,
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            )
        val preferences = TranslationPreferences(ApplicationProvider.getApplicationContext<Context>())
        try {
            runBlocking {
                controller.applyTimelinePage(timelinePage(reply), replaceWindow = true, updatePagination = true)
            }
            val replyId = reply.messageIdHex
            controller.replyingTo = controller.timeline.first { it.record.messageIdHex == replyId }.record
            var session: ConversationTranslationSession? = null
            composeRule.setContent {
                session =
                    rememberConversationTranslation(
                        appState,
                        ConversationTimelineTestIds.ACCOUNT_REF,
                        controller,
                        preferences,
                        routeActive = true,
                    )
            }
            composeRule.waitForIdle()
            val evidence = requireNotNull(session).replyLanguage
            composeRule.runOnUiThread {
                val record = controller.timeline.first { it.record.messageIdHex == replyId }.record
                val revision = translationSourceRevision(record, controller.editsByTarget[replyId])
                val source = TranslationSource(replyId, record.plaintext, "en", revision, incomingRecordedAt = 10uL)
                evidence.retain(source, TranslationRendition("English rendition", sourceLanguage = "fr"))
            }
            assertEquals("fr", evidence.forReply(replyId))

            val edited = reply.copy(plaintext = "de", edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 30uL))
            composeRule.runOnUiThread {
                controller.testApplyLiveTimelineChanges(
                    listOf(
                        TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED, edited),
                    ),
                )
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            assertNull(evidence.forReply(replyId))
        } finally {
            controller.onCleared()
            preferences.close()
        }
    }
}
