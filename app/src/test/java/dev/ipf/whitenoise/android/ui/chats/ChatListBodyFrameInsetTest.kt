package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.GLOBAL_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TOP_NOTICE_REGION_TAG
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The chat list's banner slot lives in [ChatListBodyFrame], inside scaffold content the scaffold has already
 * padded for a side cutout or a side navigation bar (#3312), and renders short Information notices (such as
 * dictation "Not sent") as a zero-height anchored overlay so the header, list viewport, and rows stay fixed (#5094).
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w780dp-h360dp-mdpi")
class ChatListBodyFrameInsetTest {
    @get:Rule
    val composeRule = createComposeRule()
    private lateinit var view: View

    /** Under landscape side insets a measured banner lines up with the playback strip on both sides. */
    @Test fun theBannerLinesUpWithThePlaybackStripUnderSideInsets() {
        val partial =
            TransientNotice(
                id = 1L,
                title = AppText.Plain(NOTICE_TITLE),
                kind = TransientNoticeKind.Partial,
            )
        render(noticeState = mutableStateOf(null), partialNotice = partial)
        dispatchSideInsets()
        val root = composeRule.onRoot().getUnclippedBoundsInRoot()
        val strip = composeRule.onNodeWithTag(STRIP_TAG).getUnclippedBoundsInRoot()
        val region = composeRule.onNodeWithTag(TOP_NOTICE_REGION_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(CUTOUT_PX.dp.value, strip.left.value, TOLERANCE)
        assertEquals((root.right - NAVIGATION_PX.dp).value, strip.right.value, TOLERANCE)
        assertEquals("the banner starts where the strip starts", strip.left.value, region.left.value, TOLERANCE)
        assertEquals("the banner ends where the strip ends", strip.right.value, region.right.value, TOLERANCE)
    }

    /** Showing and clearing an Information notice keeps Chats header, strip, viewport, and row bounds fixed (#5094). */
    @Test fun informationNoticeOverlaysWithoutMovingChatsHeaderStripOrRows() {
        val noticeState = mutableStateOf<TransientNotice?>(null)
        var rowClicks = 0
        render(noticeState = noticeState, onRowClick = { rowClicks++ })
        dispatchSideInsets()

        val before = captureLayoutBounds()
        assertEquals(0, composeRule.onAllNodesWithTag(TOP_NOTICE_REGION_TAG).fetchSemanticsNodes().size)

        composeRule.runOnUiThread {
            noticeState.value =
                TransientNotice(
                    id = 2L,
                    title = AppText.Plain(NOT_SENT_TITLE),
                    kind = TransientNoticeKind.Information,
                )
        }
        composeRule.waitForIdle()

        val badge =
            composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        val during = captureLayoutBounds()
        assertBoundsEqual("during Information notice", before, during)
        assertEquals(0, composeRule.onAllNodesWithTag(TOP_NOTICE_REGION_TAG).fetchSemanticsNodes().size)
        assertTrue("badge sits below playback strip", badge.top.value >= during.strip.bottom.value - TOLERANCE)
        assertTrue("badge respects left side inset", badge.left.value >= during.strip.left.value - TOLERANCE)
        assertTrue("badge respects right side inset", badge.right.value <= during.strip.right.value + TOLERANCE)

        composeRule.onNodeWithTag(SECOND_ROW_TAG).performClick()
        assertEquals("touches outside the badge still reach the list", 1, rowClicks)

        composeRule.runOnUiThread { noticeState.value = null }
        composeRule.waitForIdle()

        val after = captureLayoutBounds()
        assertBoundsEqual("after Information notice clears", before, after)
        assertEquals(0, composeRule.onAllNodesWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).fetchSemanticsNodes().size)
    }

    /** Large text keeps the Chats Information overlay bounded without shifting the list (#5094). */
    @Test fun largeTextInformationNoticeKeepsChatsLayoutFixed() {
        val noticeState = mutableStateOf<TransientNotice?>(null)
        render(noticeState = noticeState, fontScale = 2f)
        val before = captureLayoutBounds()

        composeRule.runOnUiThread {
            noticeState.value =
                TransientNotice(
                    id = 3L,
                    title = AppText.Plain(NOT_SENT_TITLE),
                    kind = TransientNoticeKind.Information,
                )
        }
        composeRule.waitForIdle()

        val badge =
            composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        val during = captureLayoutBounds()
        assertBoundsEqual("at 2x font scale", before, during)
        assertTrue("overlay width stays bounded", (badge.right - badge.left) <= 324.dp)
    }

    /** German pinned-order recovery guidance stays in the full-width banner so the final line stays reachable at 2x. */
    @Test
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    fun germanOrderUnconfirmedRecoveryNoticeRemainsReadableAtLargeText() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val recoveryMessage = context.getString(R.string.chat_batch_order_unconfirmed)
        val noticeState =
            mutableStateOf<TransientNotice?>(
                TransientNotice(
                    id = 4L,
                    title = AppText.Plain(recoveryMessage),
                    kind = TransientNoticeKind.Information,
                ),
            )
        render(noticeState = noticeState, fontScale = 2f)

        val region = composeRule.onNodeWithTag(TOP_NOTICE_REGION_TAG).assertIsDisplayed()
        val textNode = composeRule.onNodeWithText(recoveryMessage).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val lastLine = layout.lineCount - 1
        assertFalse("recovery notice must not ellipsize", layout.isLineEllipsized(lastLine))
        assertFalse("recovery notice must not overflow vertically", layout.didOverflowHeight)
        assertEquals(
            "recovery notice must lay out its complete localized text",
            recoveryMessage.length,
            layout.getLineEnd(lastLine, visibleEnd = true),
        )

        // Scroll the bounded top-notice region to its bottom so the final line is within the visible viewport.
        repeat(3) {
            region.performTouchInput { swipeUp() }
            composeRule.waitForIdle()
        }
        val regionBounds = region.fetchSemanticsNode().boundsInRoot
        val lastLineBottom = textNode.fetchSemanticsNode().positionInRoot.y + layout.getLineBottom(lastLine)
        assertTrue(
            "final line must reach visible bounds (lineBottom=$lastLineBottom, regionBottom=${regionBounds.bottom})",
            lastLineBottom <= regionBounds.bottom + TOLERANCE,
        )
    }

    private fun captureLayoutBounds(): LayoutBounds =
        LayoutBounds(
            header = composeRule.onNodeWithTag(HEADER_TAG).getUnclippedBoundsInRoot(),
            strip = composeRule.onNodeWithTag(STRIP_TAG).getUnclippedBoundsInRoot(),
            viewport = composeRule.onNodeWithTag(VIEWPORT_TAG).getUnclippedBoundsInRoot(),
            firstRow = composeRule.onNodeWithTag(FIRST_ROW_TAG).getUnclippedBoundsInRoot(),
        )

    private fun assertBoundsEqual(
        phase: String,
        expected: LayoutBounds,
        actual: LayoutBounds,
    ) {
        assertRectEqual("header $phase", expected.header, actual.header)
        assertRectEqual("strip $phase", expected.strip, actual.strip)
        assertRectEqual("viewport $phase", expected.viewport, actual.viewport)
        assertRectEqual("first row $phase", expected.firstRow, actual.firstRow)
    }

    private fun assertRectEqual(
        label: String,
        expected: DpRect,
        actual: DpRect,
    ) {
        assertEquals("$label top", expected.top.value, actual.top.value, TOLERANCE)
        assertEquals("$label bottom", expected.bottom.value, actual.bottom.value, TOLERANCE)
        assertEquals("$label left", expected.left.value, actual.left.value, TOLERANCE)
        assertEquals("$label right", expected.right.value, actual.right.value, TOLERANCE)
    }

    /** Applies a left display cutout and a right navigation bar, the landscape side insets. */
    private fun dispatchSideInsets() {
        composeRule.runOnUiThread {
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(CUTOUT_PX, 0, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, NAVIGATION_PX, 0))
                    .setVisible(WindowInsetsCompat.Type.navigationBars(), true)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        }
        composeRule.waitForIdle()
    }

    /** The list's scaffold content as ChatsScreen builds it: padded by the scaffold, then consuming the side insets. */
    private fun render(
        noticeState: MutableState<TransientNotice?>,
        partialNotice: TransientNotice? = null,
        fontScale: Float = 1f,
        onRowClick: () -> Unit = {},
    ) {
        val host = TopNoticeHost(SnackbarHostState(), notice = { noticeState.value }, partial = { partialNotice })
        composeRule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalTopNoticeHost provides host) {
                WhiteNoiseTheme(fontScale = fontScale) {
                    WhiteNoiseScaffold(
                        topBar = { Box(Modifier.fillMaxWidth().height(BAR_HEIGHT).testTag(HEADER_TAG)) },
                        topNoticeSlot = false,
                    ) { padding ->
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                        ) {
                            ChatListBodyFrame(
                                ttsTransport = { Box(Modifier.fillMaxWidth().height(STRIP_HEIGHT).testTag(STRIP_TAG)) },
                            ) {
                                Column(Modifier.fillMaxSize().testTag(VIEWPORT_TAG)) {
                                    Box(Modifier.fillMaxWidth().height(ROW_HEIGHT).testTag(FIRST_ROW_TAG))
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(ROW_HEIGHT)
                                            .clickable(onClick = onRowClick)
                                            .testTag(SECOND_ROW_TAG),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private data class LayoutBounds(
        val header: DpRect,
        val strip: DpRect,
        val viewport: DpRect,
        val firstRow: DpRect,
    )

    private companion object {
        const val HEADER_TAG = "chat-list-header"
        const val STRIP_TAG = "chat-list-playback-strip"
        const val VIEWPORT_TAG = "chat-list-viewport"
        const val FIRST_ROW_TAG = "chat-list-first-row"
        const val SECOND_ROW_TAG = "chat-list-second-row"
        const val NOTICE_TITLE = "Invitation accepted"
        const val NOT_SENT_TITLE = "Not sent"
        const val CUTOUT_PX = 40
        const val NAVIGATION_PX = 48
        const val TOLERANCE = 1f
        val BAR_HEIGHT = 56.dp
        val STRIP_HEIGHT = 40.dp
        val ROW_HEIGHT = 72.dp
    }
}
