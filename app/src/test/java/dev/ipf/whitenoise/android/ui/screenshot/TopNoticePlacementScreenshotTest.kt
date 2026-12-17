package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TOP_NOTICE_REGION_TAG
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.conversation.ConversationTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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

    @Composable
    private fun HostedConversation(notice: TransientNotice) {
        Column(Modifier.fillMaxSize()) {
            WhiteNoiseTopBar(title = "Alpine group", onBack = {})
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                Text("Reading aloud · Alex", Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
            ConversationTransientNoticeLayout(
                notice = notice,
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                Text(
                    "Latest message remains visible",
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                )
            }
            Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.navigationBarsPadding().padding(16.dp)) {
                    Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "group-a"
    }
}
