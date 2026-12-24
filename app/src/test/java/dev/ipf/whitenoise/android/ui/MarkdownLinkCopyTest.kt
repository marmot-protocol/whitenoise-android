package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkDisplayHostFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.messages.consumePointerInputUntilReleased
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleLongPressPositionInWindow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownLinkCopyTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Long-pressing an autolink copies its URL and never reaches the parent row's long-press actions. */
    @Test fun longPressingAutolinkCopiesItsUrlInsteadOfOpeningParentActions() {
        val url = "https://example.com/page"
        assertEquals(
            LongPressResult(copiedUrl = url, parentLongPresses = 0),
            longPress(autolinkDocument(url), visibleText = url),
        )
    }

    /** Long-pressing a bare `www.` address copies the `https://` destination a tap would open. */
    @Test fun longPressingWwwAutolinkCopiesItsHttpsDestination() {
        val typed = "www.example.network/page"
        assertEquals(
            LongPressResult(copiedUrl = "https://$typed", parentLongPresses = 0),
            longPress(autolinkDocument(typed, MarkdownAutolinkKindFfi.WWW), visibleText = typed),
        )
    }

    @Test fun longPressingExplicitLinkCopiesDestinationInsteadOfLabel() {
        val destination = "https://example.com/destination"
        val document =
            paragraphDocument(
                linkFixture(
                    dest = destination,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("visible label")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                ),
            )
        assertEquals(
            LongPressResult(copiedUrl = destination, parentLongPresses = 0),
            longPress(document, visibleText = "visible label"),
        )
    }

    @Test fun partiallyClippedRowStillCopiesThePressedLink() {
        val url = "https://example.com/clipped"
        assertEquals(
            LongPressResult(copiedUrl = url, parentLongPresses = 0),
            longPress(autolinkDocument(url), visibleText = url, partiallyClipped = true),
        )
    }

    @Test fun longPressingPlainTextStillOpensParentActions() {
        val document = paragraphDocument(MarkdownInlineFfi.Text("plain message"))
        val result = longPress(document, visibleText = "plain message")
        assertEquals(LongPressResult(copiedUrl = null, parentLongPresses = 1), result)
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
    }

    @Test fun longPressingLinkCopiesWithoutOpeningAndSubsequentTapStillOpensLink() {
        val destination = "https://example.com/long-press-copy-only"
        // Host-shaped label that mismatches the destination, so the tap after
        // the long-press still routes through the confirmation dialog (#1477
        // narrowed the dialog to exactly this spoofable shape).
        val label = "other.example"
        val document =
            paragraphDocument(
                linkFixture(
                    dest = destination,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text(label)),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                ),
            )
        val result = longPress(document, visibleText = label)
        assertEquals(LongPressResult(copiedUrl = destination, parentLongPresses = 0), result)
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithText(destination).assertIsDisplayed()
    }

    @Test fun tappingSpoofableLabeledLinkStillOpensConfirmationDialog() {
        val destination = "https://example.com/tap-target"
        val document =
            paragraphDocument(
                linkFixture(
                    dest = destination,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("your-bank.example")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                ),
            )
        composeRule.setUiOtherContent { MarkdownMessageBody(document = document, onCopyLink = {}) }
        composeRule.onNodeWithText("your-bank.example").performClick()
        composeRule.onNodeWithText(destination).assertIsDisplayed()
    }

    @Test fun tappingPlainWordLabeledLinkOpensConfirmationDialog() {
        val destination = "https://phish.example/verify"
        val document =
            paragraphDocument(
                linkFixture(
                    dest = destination,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("Verify your device")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                ),
            )
        composeRule.setUiOtherContent { MarkdownMessageBody(document = document, onCopyLink = {}) }
        composeRule.onNodeWithText("Verify your device").performClick()
        composeRule.onNodeWithText(destination).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun tappingPlainWordLinkToLongDestinationShowsAndScrollsWholeUrl() {
        val tail = "tail-marker-end"
        val destination = "https://phish.example/" + "segment/".repeat(120) + tail
        val document =
            paragraphDocument(
                linkFixture(
                    dest = destination,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("Read details")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                ),
            )
        composeRule.setUiOtherContent { MarkdownMessageBody(document = document, onCopyLink = {}) }
        composeRule.onNodeWithText("Read details").performClick()
        val urlNode = composeRule.onNodeWithText(destination)
        urlNode.assertIsDisplayed()
        val before = urlNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("long destination must scroll instead of clipping", before.maxValue() > 0f)
        urlNode.performSemanticsAction(SemanticsActions.ScrollBy) { action ->
            assertTrue("destination scrolls to its end", action(0f, before.maxValue()))
        }
        composeRule.waitForIdle()
        val after = urlNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(after.maxValue(), after.value(), 0.5f)
    }

    /** Both spellings and all applicable reasons reach the user before the native URL can be opened. */
    @Test
    fun internationalHostShowsUnicodeAndAsciiWithAllWarnings() {
        val host = MarkdownLinkDisplayHostFfi("xn--bcher-kva.example", "bücher.example")
        val reasons =
            listOf(
                MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL,
                MarkdownLinkConfirmationReasonFfi.INTERNATIONALIZED_HOST,
            )
        val destination = "https://xn--bcher-kva.example/details"
        val verdict = MarkdownLinkVerdictFfi.External(destination, host, reasons)
        val label = "Read details"
        val document =
            paragraphDocument(
                linkFixture(
                    dest = "https://bücher.example/details",
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text(label)),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                    verdict = verdict,
                ),
            )
        composeRule.setUiOtherContent { MarkdownMessageBody(document = document) }
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithText(host.ascii).assertIsDisplayed()
        composeRule.onNodeWithText(host.unicode).assertIsDisplayed()
        reasons.forEach { composeRule.onNodeWithText(string(it.disclosure())).assertExists() }
        composeRule.onNodeWithText(destination).assertExists()
        composeRule.onNodeWithText(string(R.string.cancel)).performClick()
        composeRule.onNodeWithText(destination).assertDoesNotExist()
    }

    @Test fun webLinkOpensOnlyAfterConfirmationExitCompletes() {
        var opens = 0
        var dismissals = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setUiOtherContent {
            WebLinkConfirmation(
                url = "https://example.com/confirmed",
                onConfirm = { opens++ },
                onDismiss = { dismissals++ },
            )
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        composeRule.runOnIdle {
            assertEquals(0, opens)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 2_000) { opens == 1 }
        composeRule.runOnIdle {
            assertEquals(1, opens)
            assertEquals(0, dismissals)
        }
    }

    @Test fun accessibilityCustomActionCopiesAutolink() {
        var copiedUrl: String? = null
        val url = "https://example.com/accessibility"
        composeRule.setUiOtherContent {
            MarkdownMessageBody(document = autolinkDocument(url), onCopyLink = { copiedUrl = it })
        }
        val actions = composeRule.onNodeWithText(url).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(1, actions.size)
        actions.single().action()
        composeRule.runOnIdle { assertEquals(url, copiedUrl) }
    }

    /** Long-pressing a relay address in a message copies the whole address instead of opening the row's menu. */
    @Test fun longPressingRelayAddressCopiesIt() {
        val url = "wss://relay.example.com/inbox"
        assertEquals(
            LongPressResult(copiedUrl = url, parentLongPresses = 0),
            longPress(paragraphDocument(relayAutolink(url)), visibleText = url),
        )
    }

    /**
     * Tapping a relay address, or activating it with TalkBack's copy action, copies it. It never asks to open the
     * address or hands it to another app.
     */
    @Test fun tappingRelayAddressCopiesWithoutOpening() {
        val copied = mutableListOf<String>()
        val url = "ws://relay.example.com"
        composeRule.setUiOtherContent {
            MarkdownMessageBody(document = paragraphDocument(relayAutolink(url)), onCopyLink = { copied += it })
        }
        composeRule.onNodeWithText(url).performClick()
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        val actions = composeRule.onNodeWithText(url).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        actions.single().action()
        composeRule.runOnIdle {
            assertEquals(listOf(url, url), copied)
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    /** A chat link names a chat the viewer is in, opens through the app on tap and copies its canonical link. */
    @Test fun chatLinkShowsChatNameAndOpensInApp() {
        val opened = mutableListOf<String>()
        var copiedUrl: String? = null
        val handler = InAppLinkHandler(open = { opened += it }, chatTitle = { "Book club" })
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalInAppLinkHandler provides handler) {
                MarkdownMessageBody(
                    document =
                        autolinkDocument(
                            "marmot://chat/00112233AABBCCDD",
                            classification = MarkdownLinkDestinationKindFfi.APP,
                        ),
                    onCopyLink = { copiedUrl = it },
                )
            }
        }
        composeRule.onNodeWithText("Book club").performClick()
        val actions =
            composeRule.onNodeWithText("Book club").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        actions.single().action()
        composeRule.runOnIdle {
            assertEquals(listOf("marmot://chat/00112233aabbccdd"), opened)
            assertEquals("marmot://chat/00112233aabbccdd", copiedUrl)
        }
    }

    /** Long-presses [visibleText] in a rendered [document] and reports what was copied and forwarded. */
    private fun longPress(
        document: MarkdownDocumentFfi,
        visibleText: String,
        partiallyClipped: Boolean = false,
    ): LongPressResult {
        var copiedUrl: String? = null
        var copyInvocations = 0
        var parentLongPresses = 0
        var clippingVerified = false
        composeRule.setContent {
            val linkLayouts = remember { mutableMapOf<Any, MarkdownLinkTextLayout>() }
            val rowCoordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
            val clippingModifier =
                if (partiallyClipped) {
                    Modifier.size(width = 240.dp, height = 72.dp).clipToBounds()
                } else {
                    Modifier
                }
            val rowModifier =
                if (partiallyClipped) {
                    Modifier.offset(y = (-24).dp).size(width = 240.dp, height = 96.dp)
                } else {
                    Modifier
                }
            WhiteNoiseTheme {
                Box(clippingModifier) {
                    Box(
                        rowModifier
                            .onGloballyPositioned {
                                rowCoordinates[0] = it
                                if (partiallyClipped) {
                                    clippingVerified =
                                        it.boundsInWindow().top >
                                        it.localToWindow(Offset.Zero).y
                                }
                            }.pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val longPress = awaitLongPressOrCancellation(down.id)
                                    if (longPress != null) {
                                        longPress.consume()
                                        val windowPosition =
                                            rowCoordinates[0]?.let {
                                                messageBubbleLongPressPositionInWindow(it, longPress.position)
                                            }
                                        val link = windowPosition?.let { markdownLinkDestinationAt(linkLayouts.values, it) }
                                        if (link != null) {
                                            copiedUrl = link
                                            copyInvocations++
                                            consumePointerInputUntilReleased(down.id)
                                        } else {
                                            parentLongPresses++
                                        }
                                    }
                                }
                            },
                    ) {
                        Column {
                            if (partiallyClipped) Spacer(Modifier.height(40.dp))
                            MarkdownMessageBody(
                                document = document,
                                onLinkTextLayoutChanged = { key, text, layoutResult, coordinates ->
                                    if (layoutResult != null && coordinates != null) {
                                        linkLayouts[key] = MarkdownLinkTextLayout(text, layoutResult, coordinates)
                                    } else {
                                        linkLayouts.remove(key)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithText(visibleText).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 200)
            up()
        }
        composeRule.waitForIdle()
        if (partiallyClipped) {
            assertTrue("test row must have a clipped top edge", clippingVerified)
        }
        if (copiedUrl != null) {
            assertEquals("link copy must fire exactly once", 1, copyInvocations)
        }
        return LongPressResult(copiedUrl, parentLongPresses)
    }

    /** Resolves [resId] against the test application context. */
    private fun string(resId: Int): String {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.getString(resId)
    }

    /** Wraps a single autolink of [kind] in a one-paragraph document. */
    private fun autolinkDocument(
        url: String,
        kind: MarkdownAutolinkKindFfi = MarkdownAutolinkKindFfi.URI,
        classification: MarkdownLinkDestinationKindFfi = MarkdownLinkDestinationKindFfi.WEB,
    ) = paragraphDocument(autolinkFixture(url, kind, classification))

    /** Wraps a single [inline] in a one-paragraph document. */
    private fun paragraphDocument(inline: MarkdownInlineFfi) =
        MarkdownDocumentFfi(
            truncated = false,
            blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(inline))),
            blankLinesBefore = ByteArray(0),
        )

    private data class LongPressResult(
        val copiedUrl: String?,
        val parentLongPresses: Int,
    )
}
