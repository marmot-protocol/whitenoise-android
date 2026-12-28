package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.ShellTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.chats.ChatListBodyFrame
import dev.ipf.whitenoise.android.ui.common.GLOBAL_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TOP_NOTICE_REGION_TAG
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.conversation.ConversationTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The compact invitation confirmation overlays the transcript below the playback strip. Capture it in light,
 * dark, AMOLED and large-text RTL themes.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class TopNoticePlacementScreenshotTest : ShotsComposeV2Test() {
    @Test fun light() = capture("light", dark = false)

    /** Local chat deletion at 1.5x text scale exceeds the old 300dp cap yet fits on one line within 360dp (#5228). */
    @Test fun localDeleteSingleLine() =
        capture(
            suffix = "local_delete_single_line",
            dark = false,
            titleRes = R.string.toast_chat_deleted_local,
            fontScale = 1.5f,
        )

    /** Local chat deletion at 2x RTL text wraps cleanly inside the pane's safe horizontal margins (#5228). */
    @Test fun localDeleteLargeRtl() =
        capture(
            suffix = "local_delete_large_rtl",
            dark = false,
            largeRtl = true,
            titleRes = R.string.toast_chat_deleted_local,
            fontScale = 2f,
        )

    /** Doubled text in a right-to-left locale, where the region stays bounded. */
    @Test fun largeRtl() = capture("large_rtl", dark = false, largeRtl = true)

    @Test
    fun withActionableErrorAndPartialResult() = capture("with_actionable_feedback", dark = true, withFeedback = true)

    /** Captures the existing Chats pill below active playback. */
    @Test
    fun dictationNotSentInChatsAmoled() = captureDictationNotSent("chats", conversation = false)

    /** Captures the matching pill in a conversation with room for an overlay. */
    @Test
    fun dictationNotSentInConversationAmoled() = captureDictationNotSent("conversation", conversation = true)

    /** A short window also fits the longer German copy at 2x in an RTL layout. */
    @Test
    @Config(qualifiers = "de-w320dp-h360dp-mdpi")
    fun dictationNotSentInShortConversationAmoled() {
        captureDictationNotSent("conversation_short_large_rtl", conversation = true, largeRtl = true)
    }

    /** Renders the shared notice and checks transcript clearance and composer bounds in the short fixture. */
    private fun captureDictationNotSent(
        destination: String,
        conversation: Boolean,
        largeRtl: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notice =
            TransientNotice(
                id = 4L,
                title = AppText.Resource(R.string.dictation_send_blocked),
                kind = TransientNoticeKind.Information,
            )
        val shown = mutableStateOf(notice.takeUnless { largeRtl })
        val host = TopNoticeHost(SnackbarHostState(), notice = { shown.value })
        composeRule.setContent {
            CompositionLocalProvider(
                LocalTopNoticeHost provides host,
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = if (largeRtl) 2f else 1f) {
                    Surface(Modifier.fillMaxSize()) {
                        ShellTransientNoticeLayout(notice = shown.value) {
                            if (conversation) {
                                HostedConversation(shown.value, scrollTranscript = largeRtl)
                            } else {
                                Column(Modifier.fillMaxSize()) {
                                    WhiteNoiseTopBar(title = "Chats", onBack = {})
                                    ChatListBodyFrame(ttsTransport = { PlaybackStrip() }) {
                                        Text("Alpine group", Modifier.padding(horizontal = 16.dp, vertical = 56.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val composerBefore = if (largeRtl) composerBounds() else null
        composeRule.runOnIdle { shown.value = notice }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/top_notice_dictation_not_sent_$destination.png")
        composeRule.onNodeWithText(context.getString(R.string.dictation_send_blocked)).assertIsDisplayed()
        if (composerBefore != null) {
            assertEquals("the notice keeps the composer in place", composerBefore, composerBounds())
            val pill = composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).fetchSemanticsNode().boundsInRoot
            val latest =
                composeRule
                    .onNodeWithText(LATEST_TEXT)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertTrue("the newest message stays below the pill", latest.top >= pill.bottom)
        }
    }

    /** Reads the fixed fixture editor position before or after showing the notice. */
    private fun composerBounds() = composeRule.onNodeWithText("Message").fetchSemanticsNode().boundsInRoot

    /** German pinned-order recovery guidance stays readable in full with its final line visible (#5094). */
    @Test
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    fun germanChatsOrderRecoveryNotice() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val recovery = context.getString(R.string.chat_batch_order_unconfirmed)
        val notice = TransientNotice(id = 3L, title = AppText.Plain(recovery), kind = TransientNoticeKind.Information)
        val host = TopNoticeHost(SnackbarHostState(), notice = { notice })
        composeRule.setContent {
            CompositionLocalProvider(LocalTopNoticeHost provides host) {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize()) {
                            WhiteNoiseTopBar(title = context.getString(R.string.app_name), onBack = {})
                            ChatListBodyFrame(ttsTransport = {}) {
                                Box(Modifier.fillMaxSize().padding(16.dp)) {
                                    Text("Alpine group")
                                }
                            }
                        }
                    }
                }
            }
        }
        val region = composeRule.onNodeWithTag(TOP_NOTICE_REGION_TAG).assertIsDisplayed()
        val textNode = composeRule.onNodeWithText(recovery).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val lastLine = layout.lineCount - 1
        assertFalse("German recovery notice must not be ellipsized", layout.isLineEllipsized(lastLine))
        assertFalse("German recovery notice must not overflow visually", layout.hasVisualOverflow)
        val regionBounds = region.fetchSemanticsNode().boundsInRoot
        val lastLineBottom = textNode.fetchSemanticsNode().positionInRoot.y + layout.getLineBottom(lastLine)
        assertTrue(
            "final line must be visible in German (lineBottom=$lastLineBottom, regionBottom=${regionBounds.bottom})",
            lastLineBottom <= regionBounds.bottom + 1f,
        )
        composeRule.onRoot().captureRoboImage("src/test/snapshots/top_notice_placement_chats_order_recovery_de.png")
    }

    @Suppress("LongParameterList")
    private fun capture(
        suffix: String,
        dark: Boolean,
        largeRtl: Boolean = false,
        withFeedback: Boolean = false,
        titleRes: Int = R.string.toast_invite_accepted,
        fontScale: Float = if (largeRtl) 2f else 1f,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notice =
            TransientNotice(
                id = 1L,
                title = AppText.Resource(titleRes),
                conversation = ConversationNoticeDestination(ACCOUNT, GROUP),
                kind = TransientNoticeKind.Confirmation,
            )
        val partial =
            notice
                .copy(
                    id = 2L,
                    title = AppText.Plain("Invited some members"),
                    detail = AppText.Plain("One member still needs an invite"),
                    kind = TransientNoticeKind.Partial,
                ).takeIf { withFeedback }
        val host = TopNoticeHost(SnackbarHostState(), notice = { notice }, partial = { partial })
        composeRule.setContent {
            if (withFeedback) {
                LaunchedEffect(host) {
                    host.snackbarHostState.showSnackbar(
                        ToastSnackbarVisuals(
                            message = context.getString(R.string.toast_send_connection_failed),
                            copyable = true,
                            copyText = "operation=MESSAGE_SEND",
                        ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalTopNoticeHost provides host,
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    Surface(Modifier.fillMaxSize()) {
                        ShellTransientNoticeLayout(notice = notice) { HostedConversation(notice) }
                    }
                }
            }
        }
        if (withFeedback) {
            composeRule.onNodeWithContentDescription(context.getString(R.string.copy)).assertExists()
            composeRule.onNodeWithText("One member still needs an invite").assertIsDisplayed()
        }
        composeRule.onNodeWithText(context.getString(titleRes)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/top_notice_placement_$suffix.png")
    }

    /** Mounts the conversation notice between sample playback and the transcript and composer fixture. */
    @Composable
    private fun HostedConversation(
        notice: TransientNotice?,
        scrollTranscript: Boolean = false,
    ) {
        Column(Modifier.fillMaxSize()) {
            WhiteNoiseTopBar(title = "Alpine group", onBack = {})
            PlaybackStrip()
            ConversationTransientNoticeLayout(
                notice = notice,
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                val messageInsets =
                    if (scrollTranscript) {
                        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)
                    } else {
                        Modifier.padding(12.dp)
                    }
                Text(LATEST_TEXT, modifier = Modifier.align(Alignment.BottomEnd).then(messageInsets))
            }
            Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.navigationBarsPadding().padding(16.dp)) {
                    Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    /** Holds playback chrome in the same position in both destinations. */
    @Composable
    private fun PlaybackStrip() {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
            Text("Reading aloud · Alex", Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "group-a"
        const val LATEST_TEXT = "Latest message remains visible"
    }
}
