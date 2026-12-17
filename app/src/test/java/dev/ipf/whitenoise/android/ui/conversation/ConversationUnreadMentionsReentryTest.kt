package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Exercises the real remembered projection while entry-session state changes with the same chat and controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationUnreadMentionsReentryTest {
    @get:Rule
    val rule = createComposeRule()

    private var session by mutableStateOf(EntrySession())
    private lateinit var projection: ConversationUnreadMentions

    /** New state objects start with the same values, then only the new visit advances its read position. */
    @Test
    fun notificationReentryTracksTheCurrentReadPositionAndAnchoring() {
        composeMentions()
        rule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            projection.messageIds.value == listOf("mention-1", "mention-2")
        }
        assertMentions("mention-1", "mention-2")
        val previous = session
        rule.runOnIdle { session = EntrySession() }
        assertMentions("mention-1", "mention-2")

        rule.runOnIdle { session.anchored.value = false }
        assertMentions()
        rule.runOnIdle { session.anchored.value = true }
        assertMentions("mention-1", "mention-2")

        rule.runOnIdle { session.anchor.value = "mention-1" }
        // The jump reads the first id from this exact projection, so it must skip the already-read mention.
        assertMentions("mention-2")
        rule.runOnIdle {
            previous.anchor.value = null
            previous.anchored.value = false
        }
        assertMentions("mention-2")
        rule.runOnIdle { session.anchor.value = "mention-2" }
        assertMentions()

        // A new entry session can start even when the previous visit had no remaining mentions.
        rule.runOnIdle { session = EntrySession(anchor = mutableStateOf("mention-1")) }
        assertMentions("mention-2")
        rule.runOnIdle { session.anchor.value = "mention-2" }
        assertMentions()
    }

    /** Uses production mention detection and timeline filtering with local records and a test identity resolver. */
    private fun composeMentions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { SELF_ACCOUNT },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        val chat = ChatRowPortFixtures.item()
        val controller = ConversationController(appState, chat.group)
        controller.timeline =
            listOf(
                localTimelineMessage(timelineAppMessage("read-boundary")),
                mention("mention-1"),
                mention("mention-2"),
            )
        rule.setContent {
            val current = session
            val mentions =
                rememberConversationUnreadMentions(
                    appState = appState,
                    controller = controller,
                    chat = chat,
                    selfAccountIdHex = SELF_ACCOUNT,
                    entryUnreadSessionIdentity = current,
                    entryRow = null,
                    initialTimelineAnchoredState = current.anchored,
                    readAnchor = current.anchor,
                )
            SideEffect { projection = mentions }
        }
    }

    /** Both the jump targets and the count must follow the current session. Zero hides the control. */
    private fun assertMentions(vararg ids: String) {
        rule.runOnIdle {
            assertEquals(ids.toList(), projection.messageIds.value)
            assertEquals(ids.size, projection.count.value)
        }
    }

    /** Creates a local timeline message whose content mentions the test reader. */
    private fun mention(id: String) =
        localTimelineMessage(
            timelineAppMessage(id).copy(
                contentTokens =
                    MarkdownDocumentFfi(
                        truncated = false,
                        blocks =
                            listOf(
                                MarkdownBlockFfi.Paragraph(
                                    listOf(
                                        MarkdownInlineFfi.NostrMention(
                                            MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, "npub-test-reader"),
                                        ),
                                    ),
                                ),
                            ),
                        blankLinesBefore = ByteArray(0),
                    ),
            ),
        )

    private class EntrySession(
        val anchor: MutableState<String?> = mutableStateOf("read-boundary"),
        val anchored: MutableState<Boolean> = mutableStateOf(true),
    )

    private companion object {
        val SELF_ACCOUNT = "aa".repeat(32)
    }
}
