package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5860: Search GIFs launcher availability stays aligned with [ComposerGate.COMPOSER] on frame 1
 * instead of blocking behind `controller.canSendMessages` or route-transition freeze, while sheet dismissal and
 * send-time safety guards remain enforced.
 */
class ConversationGiphyPickerCoverageTest {
    private val pickerPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationGiphyPicker.kt"

    /** Launcher predicate stays decoupled from `canSendMessages` and transition freeze, while dismissal stays wired. */
    @Test
    fun giphyPickerLauncherSeparatesFromPresentationFreezeAndCanSendMessages() {
        val source = appModuleSource(pickerPath)
        val launcherDecl =
            source
                .substringAfter("internal fun giphyPickerLauncherAvailable(")
                .substringBefore("\n\n")
        assertTrue("launcher must require apiKeyConfigured", "apiKeyConfigured" in launcherDecl)
        assertTrue(
            "launcher must require ComposerGate.COMPOSER",
            "composerGate == ComposerGate.COMPOSER" in launcherDecl,
        )
        assertTrue("launcher must require ownsForegroundPresentation", "ownsForegroundPresentation" in launcherDecl)
        assertTrue("launcher must require !editing", "!editing" in launcherDecl)
        assertTrue("launcher must require windowAllowsSend", "windowAllowsSend" in launcherDecl)
        assertFalse("launcher must not gate on canSendMessages", "canSendMessages" in launcherDecl)
        assertFalse("launcher must not gate on freezeRoutePresentation", "freezeRoutePresentation" in launcherDecl)

        val rememberPicker = source.functionBody("rememberConversationGiphyPicker")
        assertTrue(
            "picker must compute launcher via giphyPickerLauncherAvailable",
            "giphyPickerLauncherAvailable(" in rememberPicker,
        )
        assertTrue(
            "picker must observe route target via LocalControlHandoffEndpointCurrent",
            "val routeTarget = LocalControlHandoffEndpointCurrent.current" in rememberPicker,
        )
        assertTrue(
            "picker must gate pending open and sheet on launcherAvailable, routeTarget, and presentation",
            "val canHoldOpen = launcherAvailable && routeTarget && !presentation.transcriptRoutedAway" in
                rememberPicker &&
                "val sheetAvailable = canHoldOpen && !presentation.freezeRoutePresentation" in rememberPicker,
        )
        val effectReset =
            "LaunchedEffect(canHoldOpen, presentation.freezeRoutePresentation) { if (!sheetAvailable) resetPicker() }"
        assertTrue(
            "picker must clear open state when launcher, route target, or presentation disallows sheet",
            "SideEffect { if (!canHoldOpen) resetPicker() }" in rememberPicker &&
                effectReset in rememberPicker &&
                "open = false" in rememberPicker,
        )
        assertTrue(
            "launcher click must require canHoldOpen to avoid latching open",
            "{ if (canHoldOpen) open = true }" in rememberPicker,
        )
        assertTrue(
            "picker must defer sheet dismissal to onAccepted with activeSendToken and reset via onSettled",
            "activeSendToken == token" in rememberPicker &&
                "onSettled = { if (activeSendToken == token) activeSendToken = 0 }" in rememberPicker,
        )
        assertFalse("picker must not gate on controller.canSendMessages", "canSendMessages" in rememberPicker)
    }

    /** Send-time guard delegates delivery to `controller.send` and approves session URL only inside `onAccepted`. */
    @Test
    fun giphySendDelegatesToControllerSendAndApprovesOnlyOnAccepted() {
        val source = appModuleSource(pickerPath)
        val sendBody = source.functionBody("sendPickedGiphy")
        assertFalse("sendPickedGiphy must not require controller.canSendMessages", "canSendMessages" in sendBody)
        assertTrue(
            "sendPickedGiphy must check ownsRetainedForegroundPresentation",
            "ownsRetainedForegroundPresentation" in sendBody,
        )
        assertTrue("sendPickedGiphy must check editingMessageId != null", "editingMessageId != null" in sendBody)
        assertTrue("sendPickedGiphy must check window.allowsSend", "window.allowsSend" in sendBody)
        assertTrue(
            "sendPickedGiphy must approve session URL only inside onAccepted via approveSessionGiphyIfOwned",
            "approveSessionGiphyIfOwned(controller, it.url)" in sendBody &&
                sendBody.indexOf("onAccepted = {") < sendBody.indexOf("approveSessionGiphyIfOwned(controller, it.url)"),
        )
        assertTrue(
            "sendPickedGiphy must disable reply consumption and edit hijacking",
            "consumeReply = false," in sendBody && "allowEdit = false," in sendBody,
        )
    }
}
