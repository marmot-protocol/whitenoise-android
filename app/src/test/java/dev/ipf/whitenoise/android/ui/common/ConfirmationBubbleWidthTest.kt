package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.NoticeTier
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies that [ConfirmationBubble] sizes to its contents within the active pane's safe width and
 * 12dp side margins instead of forcing an early wrap at 300dp (#5228).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConfirmationBubbleWidthTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun localDeleteConfirmationUsesAvailableWidthAndStaysSingleLine() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val message = context.getString(R.string.toast_chat_deleted_local)
        val notice = TransientNotice(id = 1L, title = AppText.Plain(message), kind = TransientNoticeKind.Confirmation)

        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 1.5f) {
                Surface(Modifier.width(PANE_WIDTH).height(PANE_HEIGHT)) {
                    AnchoredConfirmationBubble(notice = notice, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        val bubble = composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed()
        val bounds = bubble.getUnclippedBoundsInRoot()
        val lines = textLineCount(message)
        assertEquals("Expected delete confirmation to stay on one line when pane width permits", 1, lines)
        assertTrue("Expected bubble width (${bounds.width}) to exceed legacy 300dp cap", bounds.width > 300.dp)
        assertTrue("Expected left outer margin >= 12dp, got ${bounds.left}", bounds.left >= OUTER_MARGIN)
        assertTrue(
            "Expected right outer margin >= 12dp, got right=${bounds.right}",
            bounds.right <= PANE_WIDTH - OUTER_MARGIN,
        )
    }

    @Test
    fun shortConfirmationStaysCompact() {
        val message = "Admin removed"
        val notice = TransientNotice(id = 1L, title = AppText.Plain(message), kind = TransientNoticeKind.Confirmation)

        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(PANE_WIDTH).height(PANE_HEIGHT)) {
                    AnchoredConfirmationBubble(notice = notice, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        val bounds =
            composeRule
                .onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(1, textLineCount(message))
        assertTrue("Expected short confirmation to stay compact, got ${bounds.width}", bounds.width < 220.dp)
    }

    @Test
    fun narrowPaneAndLargeRtlWrapWithinSafeMargins() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val message = context.getString(R.string.toast_chat_deleted_local)
        val notice = TransientNotice(id = 1L, title = AppText.Plain(message), kind = TransientNoticeKind.Confirmation)

        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WhiteNoiseTheme(fontScale = 2f) {
                    Surface(Modifier.width(NARROW_PANE_WIDTH).height(PANE_HEIGHT)) {
                        AnchoredConfirmationBubble(notice = notice, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        val bounds =
            composeRule
                .onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue("Expected wrapped lines on narrow 2x RTL pane", textLineCount(message) >= 2)
        assertTrue("Expected left margin >= 12dp, got ${bounds.left}", bounds.left >= OUTER_MARGIN)
        assertTrue(
            "Expected right margin >= 12dp, got right=${bounds.right}",
            bounds.right <= NARROW_PANE_WIDTH - OUTER_MARGIN,
        )
    }

    @Test
    fun showingAndClearingConfirmationLeavesChatRowsSteady() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val message = context.getString(R.string.toast_chat_deleted_local)
        var currentNotice by mutableStateOf<TransientNotice?>(null)

        composeRule.setContent {
            val host = TopNoticeHost(SnackbarHostState(), notice = { currentNotice })
            CompositionLocalProvider(LocalTopNoticeHost provides host) {
                WhiteNoiseTheme(fontScale = 1.35f) {
                    Surface(Modifier.width(PANE_WIDTH).height(PANE_HEIGHT)) {
                        Column(Modifier.fillMaxWidth()) {
                            TopNoticeSlot()
                            Text("Chat row one", Modifier.testTag(CHAT_ROW_TAG))
                        }
                    }
                }
            }
        }

        val topBefore = composeRule.onNodeWithTag(CHAT_ROW_TAG).getUnclippedBoundsInRoot().top
        currentNotice =
            TransientNotice(
                id = 1L,
                title = AppText.Plain(message),
                kind = TransientNoticeKind.Confirmation,
            )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed()
        val topDuring = composeRule.onNodeWithTag(CHAT_ROW_TAG).getUnclippedBoundsInRoot().top
        assertEquals(topBefore.value, topDuring.value, 0.5f)

        currentNotice = null
        composeRule.waitForIdle()
        val topAfter = composeRule.onNodeWithTag(CHAT_ROW_TAG).getUnclippedBoundsInRoot().top
        assertEquals(topBefore.value, topAfter.value, 0.5f)
    }

    @Test
    fun mediaHostConfirmationUsesSameSharedBubbleSizing() {
        val message = "Chat deleted from this device"
        val hostState = SnackbarHostState()

        composeRule.setContent {
            LaunchedEffect(hostState) {
                hostState.showSnackbar(
                    ToastSnackbarVisuals(
                        message = message,
                        tier = NoticeTier.Confirmation,
                    ),
                )
            }
            WhiteNoiseTheme(fontScale = 1.5f) {
                Surface(Modifier.width(PANE_WIDTH).height(PANE_HEIGHT)) {
                    Box(Modifier.fillMaxWidth()) {
                        SnackbarHost(
                            hostState = hostState,
                            modifier = Modifier.align(Alignment.TopCenter),
                            snackbar = { SwipeDismissibleSnackbar(it, overlayConfirmation = true) },
                        )
                    }
                }
            }
        }

        val textNode = composeRule.onNodeWithText(message).assertIsDisplayed()
        val bounds = textNode.getUnclippedBoundsInRoot()
        assertEquals("Expected media-host confirmation to stay on one line", 1, textLineCount(message))
        assertTrue("Expected media-host text left margin >= 12dp, got ${bounds.left}", bounds.left >= OUTER_MARGIN)
        assertTrue(
            "Expected media-host text right margin <= pane - 12dp, got ${bounds.right}",
            bounds.right <= PANE_WIDTH - OUTER_MARGIN,
        )
    }

    private fun textLineCount(text: String): Int {
        val results = mutableListOf<TextLayoutResult>()
        val node = composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single().lineCount
    }

    private companion object {
        val PANE_WIDTH: Dp = 360.dp
        val NARROW_PANE_WIDTH: Dp = 240.dp
        val PANE_HEIGHT: Dp = 240.dp
        val OUTER_MARGIN: Dp = 12.dp
        const val CHAT_ROW_TAG = "confirmation-bubble-chat-row"
    }
}
