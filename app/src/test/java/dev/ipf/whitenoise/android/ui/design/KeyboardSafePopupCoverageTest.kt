package dev.ipf.whitenoise.android.ui.design

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageOverlayFrameProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeyboardSafePopupCoverageTest {
    @Test fun bottomAnchoredPopupPositionProviderPinsContentToWindowBottom() {
        val offset = bottomAnchoredPosition(windowSize = IntSize(360, 800), popupContentSize = IntSize(360, 240))
        assertEquals(0, offset.x)
        assertEquals(560, offset.y)
    }

    @Test fun bottomAnchoredPopupPositionProviderUsesImeShrunkVisibleFrame() {
        // windowSize comes from the host visible display frame, which already
        // excludes the IME under adjustResize; do not subtract IME insets again.
        val offset = bottomAnchoredPosition(windowSize = IntSize(360, 400), popupContentSize = IntSize(360, 240))
        assertEquals(0, offset.x)
        assertEquals(160, offset.y)
    }

    @Test fun bottomAnchoredPopupPositionProviderKeepsBottomPinnedWhenContentIsOversized() {
        val offset = bottomAnchoredPosition(windowSize = IntSize(360, 400), popupContentSize = IntSize(360, 520))
        assertEquals(0, offset.x)
        assertEquals(-120, offset.y)
    }

    @Test fun bottomAnchoredPopupPositionProviderCentersHorizontallyWhenNarrowerThanWindow() {
        val offset = bottomAnchoredPosition(windowSize = IntSize(360, 800), popupContentSize = IntSize(280, 200))
        assertEquals(40, offset.x)
        assertEquals(600, offset.y)
    }

    /** The overlay stays one zero-size Box child, sized only by its optional caller anchor modifier. */
    @Test fun keyboardSafePopupUsesZeroSizeBoxWrapper() {
        val body = keyboardSafePopupSource().readText().functionBody("KeyboardSafePopup")
        assertTrue("overlay must stay in a single zero-size Box wrapper", "Box(modifier) {" in body)
        assertTrue(
            "a fully hidden overlay must not emit popup siblings into the caller layout",
            "if (!surface.visible) return@Box" in body,
        )
    }

    @Test fun keyboardSafePopupScrimAndContentAreNonFocusableWithManualDismiss() {
        val body = keyboardSafePopupSource().readText()
        assertTrue("shared popup properties must disable focus stealing", "focusable = false" in body)
        assertTrue(
            "full-window popups must not claim the system Back-gesture edges",
            "excludeFromSystemGesture = false" in body,
        )
        assertTrue(
            "outside taps must be owned by the scrim, not Popup's built-in dismiss",
            "dismissOnClickOutside = false" in body,
        )
        assertTrue(
            "scrim must consume outside taps instead of letting them click through",
            "detectTapGestures { currentRequestDismiss() }" in body,
        )
        assertEquals(
            "scrim and content popups must share the same non-focusable properties",
            2,
            Regex(
                """properties\s*=\s*keyboardSafePopupProperties""",
            ).findAll(body.functionBody("KeyboardSafePopup")).count(),
        )
    }

    @Test fun keyboardSafePopupDismissesBeforeTheImeBackCallback() {
        val body = keyboardSafePopupSource().readText().functionBody("KeyboardSafePopup")
        assertTrue(
            "Back must use overlay priority so the sheet closes before the IME",
            "OnBackInvokedDispatcher.PRIORITY_OVERLAY" in body,
        )
        assertTrue(
            "preview hosts without a platform dispatcher still need Back dismissal",
            "BackHandler(enabled = true, onBack = onBack)" in body &&
                "if (!currentConsumeBack()) requestDismiss()" in body,
        )
    }

    /** Callers can style and name the scrim, and an unnamed scrim still reads as a localized Dismiss button. */
    @Test fun keyboardSafePopupAcceptsCallerScrimStylingAndSemantics() {
        val source = keyboardSafePopupSource().readText()
        val body = source.functionBody("KeyboardSafePopup")
        assertTrue("scrim customization must remain optional", "scrimModifier: Modifier = Modifier" in source)
        assertTrue("the full-window dismissal scrim must apply caller decoration", ".then(scrimModifier)" in body)
        val afterCaller = body.substringAfter(".then(scrimModifier)")
        assertTrue(
            "every scrim must default to a localized Dismiss button that a caller's own name and role override",
            "contentDescription = dismissLabel" in afterCaller && "role = Role.Button" in afterCaller,
        )
        assertTrue(
            "the popup's own dismissal action must name itself",
            "onClick(label = dismissLabel)" in body.substringBefore(".then(scrimModifier)"),
        )
    }

    /** The popup passes the caller's position provider through to the platform popup. */
    @Test fun keyboardSafePopupAcceptsCallerPositionProvider() {
        val source = keyboardSafePopupSource().readText()
        val body = source.functionBody("KeyboardSafePopup")
        assertTrue(
            "positioning must stay caller-controlled",
            "popupPositionProvider: PopupPositionProvider" in source &&
                "popupPositionProvider = popupPositionProvider" in body,
        )
    }

    @Test fun bottomAnchoredProvidersAndAgentPopupUseBottomAnchorTransformOrigin() {
        val source = keyboardSafePopupSource().readText()
        val body = source.functionBody("KeyboardSafePopup")
        val agentBody =
            sourceFile("ui/conversation/agent/AgentSelectorMenu.kt")
                .readText()
                .functionBody("AgentSelectorPopup")
        assertTrue(
            "AboveWindowYPopupPositionProvider must default to bottomAnchored",
            "popupPositionProvider === BottomAnchoredPopupPositionProvider" in source &&
                "popupPositionProvider is AboveWindowYPopupPositionProvider" in source &&
                "surface.modifier(bottomAnchored)" in body,
        )
        assertTrue(
            "AgentSelectorPopup must bind bottomAnchored to placement and keep choice during exit",
            "bottomAnchored = position.placedAbove" in agentBody &&
                "remember(expanded)" !in agentBody,
        )
    }

    @Test fun messageActionMenuUsesKeyboardSafePopup() {
        val body = messageActionsSource().readText().functionBody("MessageActionMenu")
        val focusedSource = focusedMessageActionsSource().readText()
        val focusedBody = focusedSource.functionBody("FocusedMessageActions")
        val scrollSource = sourceFile("ui/common/WhiteNoiseScrollContainers.kt").readText()
        val scrollBinding = ".verticalScroll(state, overscrollEffect, enabled, flingBehavior, reverseScrolling)"
        assertTrue("Native commands must reach the focused presentation", "FocusedMessageActions(" in body)
        listOf(
            "sourceBounds = pressedBounds",
            "touchY = pressedY",
            "touchX = pressedX",
            "actions = actions",
            "previewReady = previewReady",
            "onDismiss = onDismissRequest",
        ).forEach { binding -> assertTrue("Missing native binding: $binding", binding in body) }
        assertTrue("Focused presentation must use the keyboard-safe owner", "KeyboardSafePopup(" in focusedBody)
        assertTrue("Dismissal must reach the native owner", "onDismissRequest = onDismiss" in focusedBody)
        listOf(body, focusedBody).forEach { layer ->
            assertFalse(
                "Message presentation should not duplicate the scrim popup",
                Regex("""Popup\s*\(\s*properties\s*=\s*PopupProperties\(""").containsMatchIn(layer),
            )
        }
        assertTrue(
            "The overlay must own the whole window so the stack can travel inside it",
            "popupPositionProvider = FocusedMessageOverlayFrameProvider" in focusedBody,
        )
        assertTrue(
            "The travel range must be the full-height frame the system bars leave behind",
            "val frameInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)" in focusedBody &&
                "windowInsetsPadding(frameInsets)" in focusedBody &&
                "frameHeightPx = constraints.maxHeight" in focusedBody,
        )
        assertTrue(
            "Frozen message bounds and the original touch point must own where the stack rests",
            "anchorCenterPx = sourceBounds?.center?.y ?: touchY?.roundToInt()" in focusedBody &&
                "topInsetPx = topInsetPx" in focusedBody &&
                "frameInsets.getTop(density)" in focusedBody &&
                "previewCenterInStackPx = previewCenterInStackPx" in focusedBody,
        )
        assertTrue(
            "Tall action content must scroll inside the menu surface within the keyboard-safe frame",
            ".heightIn(max = maxHeight)" in focusedBody &&
                "scrollState = rememberScrollState()" in focusedBody &&
                "Modifier.fadingVerticalScroll(scrollState)" in focusedActionMenuBody() &&
                scrollBinding in scrollSource,
        )
        assertTrue(
            "A re-shown popup reports no height on its first frame and must not be placed on it",
            "if (stackHeightPx <= 0) return@LaunchedEffect" in focusedSource,
        )
    }

    @Test fun focusedFrameStartsAtTheWindowOrigin() {
        assertEquals(
            "The overlay frame starts at the window origin, even when the source is offset",
            IntOffset.Zero,
            FocusedMessageOverlayFrameProvider.calculatePosition(
                anchorBounds = IntRect(60, 300, 200, 360),
                windowSize = IntSize(360, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = IntSize(360, 800),
            ),
        )
    }

    @Test fun hiddenMessageStackRemainsInvisibleInaccessibleAndInert() {
        val focusedBody = focusedMessageActionsSource().readText().functionBody("FocusedMessageActions")
        val visibilitySource = messageActionsSource().resolveSibling("FocusedMessageStackVisibility.kt").readText()
        assertTrue(
            "The stack must remain transparent until its layout, its placement and the preview are ready",
            "measured = it.width > 0 && it.height > 0" in focusedBody &&
                "stackVisible = measured && previewReady && travel.placed && !imeVisible" in focusedBody &&
                ".focusedStackAlpha(stackDrawable, lift)" in focusedBody &&
                ".focusedStackInputGuard(controlsVisible)" in focusedBody &&
                "alpha = if (visible) 1f else 0f" in visibilitySource &&
                "Modifier.clearAndSetSemantics {}.pointerInput(Unit)" in visibilitySource &&
                "awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }" in visibilitySource,
        )
    }

    @Test fun reactionDetailsSheetUsesKeyboardSafePopup() {
        val body = reactionsSource().readText().functionBody("ReactionDetailsSheet")
        assertTrue("ReactionDetailsSheet should use the shared keyboard-safe overlay", "KeyboardSafePopup(" in body)
        assertTrue(
            "ReactionDetailsSheet should open beside the tapped reactions like the long-press menu",
            "rememberReactionDetailsPlacement(" in body && "placement.provider" in body,
        )
        assertFalse(
            "ReactionDetailsSheet must not pin a sheet over the composer",
            "BottomAnchoredPopupPositionProvider" in body,
        )
        assertFalse("ReactionDetailsSheet must not use focus-stealing ModalBottomSheet", "ModalBottomSheet(" in body)
    }

    @Test fun forwardMessagePickerUsesItsOwnFullScreenDialog() {
        val body = forwardPickerSource().readText().functionBody("ForwardMessagePickerFullScreen")
        assertTrue(
            "ForwardMessagePicker must own a full-screen modal window",
            "Dialog(" in body && "usePlatformDefaultWidth = false" in body,
        )
        assertFalse("ForwardMessagePicker must not use a popup overlay", "KeyboardSafePopup(" in body)
    }

    private fun keyboardSafePopupSource(): File = sourceFile("ui/design/KeyboardSafePopup.kt")

    private fun messageActionsSource(): File = sourceFile("ui/conversation/messages/MessageActions.kt")

    private fun forwardPickerSource(): File = sourceFile("ui/conversation/messages/ForwardMessagePicker.kt")

    private fun focusedMessageActionsSource(): File = sourceFile("ui/conversation/messages/FocusedMessageActions.kt")

    private fun focusedActionMenuBody(): String =
        sourceFile("ui/conversation/messages/FocusedMessageActionGrid.kt").readText().functionBody("FocusedActionMenu")

    private fun reactionsSource(): File = sourceFile("ui/conversation/reactions/Reactions.kt")

    private fun sourceFile(relativePath: String): File = mainSourceFile(relativePath)

    private fun bottomAnchoredPosition(
        windowSize: IntSize,
        popupContentSize: IntSize,
    ) = BottomAnchoredPopupPositionProvider.calculatePosition(
        anchorBounds = IntRect(0, 0, 0, 0),
        windowSize = windowSize,
        layoutDirection = LayoutDirection.Ltr,
        popupContentSize = popupContentSize,
    )
}
