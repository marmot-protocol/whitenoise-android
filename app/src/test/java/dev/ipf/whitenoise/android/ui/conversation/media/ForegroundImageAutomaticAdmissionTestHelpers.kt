@file:Suppress("FunctionNaming") // Compose test helper composables use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaPng
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

internal const val FOREGROUND_ADMISSION_WAIT_MILLIS = 15_000L
internal const val FOREGROUND_ADMISSION_TILE_TAG = "foreground-admission-tile"

/** Verifies pre-validation Wi-Fi holds automatic download and recovers once Wi-Fi validates. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyPreValidationWifiRecovery(grid: Boolean) {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = false)
    applyPermissions()
    mountImage(grid = grid)
    awaitDownloadAffordance()
    assertEquals("pre-validation Wi-Fi must not issue automatic demands", 0, fixture.automaticDemands.get())
    assertNoRetry()

    composeRule.runOnIdle {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
    }
    awaitSingleTransfer()
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    assertEquals(1, fixture.automaticDemands.get())
}

/** Verifies Battery Saver or metered Data Saver holds automatic download and recovers once lifted. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifySystemSaverRecovery(
    grid: Boolean,
    meteredDataSaver: Boolean,
) {
    if (meteredDataSaver) {
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Mobile, true)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, true)
        setNetwork(
            types = setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered),
            validated = true,
            systemSaverRestricted = true,
        )
    } else {
        setNetwork(
            types = setOf(MediaAutoDownloadNetwork.WiFi),
            validated = true,
            systemSaverRestricted = true,
        )
    }
    applyPermissions()
    mountImage(grid = grid)
    awaitDownloadAffordance()
    assertEquals("system saver must hold automatic demands", 0, fixture.automaticDemands.get())
    assertNoRetry()

    composeRule.runOnIdle {
        fixture.state.network.noteSystemSaverRestricted(false)
    }
    awaitSingleTransfer()
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    assertEquals(1, fixture.automaticDemands.get())
}

/** Verifies validated Wi-Fi waits in native permission admission until approval lands. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyValidatedWifiPermissionWait(grid: Boolean) {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
    mountImage(grid = grid)
    awaitPermissionWaiter()
    assertEquals("unapplied native permission must hold MDK demand", 0, fixture.automaticDemands.get())
    assertNoRetry()

    composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
    awaitSingleTransfer()
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    assertEquals(1, fixture.automaticDemands.get())
}

/** Verifies a temporary refusal during a permission refresh stays pending and succeeds once re-applied. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyTemporaryRefusalRecovery(
    grid: Boolean,
    refusal: AttachmentTransferStateFfi,
) {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
    applyPermissions()
    fixture.automaticRefusal = refusal
    fixture.automaticPolicyBlocks.set(1)
    fixture.onAutomaticPolicyBlock = { fixture.state.refreshNativeAttachmentPermissions() }
    mountImage(grid = grid)
    awaitSingleTransfer()
    assertNoRetry()
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    assertEquals(2, fixture.automaticDemands.get())
}

/** Mounts either a single [MediaImageBubble] or an album [MediaImageGridTile]. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.mountImage(
    grid: Boolean,
    sender: String = "aa".repeat(32),
) {
    composeRule.setContent {
        WhiteNoiseTheme {
            if (grid) {
                GridTile(sender = sender)
            } else {
                Bubble(sender = sender)
            }
        }
    }
}

/** Production single-image bubble bound to slot 0. */
@Composable
private fun ForegroundImageAutomaticAdmissionCoverageTest.Bubble(sender: String) {
    MediaImageBubble(
        item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = sender)),
        reference = reference(0),
        attachmentIndex = 0,
        controller = controller,
        appState = fixture.state,
        onOpenConversationMedia = {},
        mine = false,
    )
}

/** Production album grid tile bound to slot 0. */
@Composable
private fun ForegroundImageAutomaticAdmissionCoverageTest.GridTile(sender: String) {
    MediaImageGridTile(
        messageIdHex = request(0).messageIdHex,
        attachmentIndex = 0,
        reference = reference(0),
        controller = controller,
        appState = fixture.state,
        mine = false,
        onTap = {},
        overflowCount = 0,
        modifier = Modifier.size(160.dp).testTag(FOREGROUND_ADMISSION_TILE_TAG),
        sender = sender,
    )
}

/** Sets the fixture's active network types, validation state, and system saver state. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.setNetwork(
    types: Set<MediaAutoDownloadNetwork>,
    validated: Boolean,
    systemSaverRestricted: Boolean = false,
    triggerRefresh: Boolean = true,
) {
    val network = fixture.state.network
    network.hasActiveNetworkSnapshot = true
    network.activeNetworkTypesSnapshot = types
    network.systemSaverRestrictedSnapshot = systemSaverRestricted
    network.validatedInternetNetworks.update(1L, available = validated)
    if (triggerRefresh) {
        network.noteUsableValidatedInternetSnapshot()
    }
}

/** Pumps Robolectric's Main looper without stalling 2s per poll for an unmounted Compose root. */
internal fun awaitOnMainLooper(
    timeoutMillis: Long = FOREGROUND_ADMISSION_WAIT_MILLIS,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (true) {
        ShadowLooper.idleMainLooper()
        if (condition()) return
        if (System.nanoTime() >= deadline) {
            throw AssertionError("Condition still not satisfied after $timeoutMillis ms")
        }
        Thread.sleep(10)
    }
}

/** Triggers a native permission refresh and waits until [ACCOUNT] has an applied revision. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.applyPermissions() {
    val permissions = fixture.state.attachmentPermissionRefresh.permissions
    fixture.state.refreshNativeAttachmentPermissions()
    awaitOnMainLooper { permissions.appliedRevision(ACCOUNT) != null }
}

/** Waits until the foreground loader has finished cache probes and is actively awaiting native permission. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.awaitPermissionWaiter() {
    val permissions = fixture.state.attachmentPermissionRefresh.permissions
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        permissions.waitersForTest.value >= 2
    }
}

/** Waits until the uncached surface settles on the explicit Download affordance. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.awaitDownloadAffordance() {
    val downloadLabel = appString(R.string.media_tap_to_download)
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(downloadLabel).fetchSemanticsNodes().isNotEmpty()
    }
}

/** Waits until exactly one native transfer call is admitted. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.awaitSingleTransfer() {
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        fixture.calls.size == 1
    }
}

/** Waits until the decoded image is displayed with no Retry affordance. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.awaitLoaded() {
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
    }
    composeRule.onNodeWithContentDescription(reference(0).fileName).assertIsDisplayed()
    assertNoRetry()
}

/** Asserts that no Retry affordance is present on screen. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.assertNoRetry() {
    composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
}

/** Returns valid synthetic PNG bytes for exercising the real preview decoder. */
internal fun imageBytes() = msgMediaPng { it.eraseColor(0xff286a9a.toInt()) }

/** Verifies an actionable MDK policy block renders calmly, clears on tap, and executes explicit demand. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyActionablePolicyBlockAndExplicitTap(
    grid: Boolean,
    reason: PolicyBlockReasonFfi,
    captionRes: Int,
    descriptionRes: Int,
) {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
    applyPermissions()
    fixture.automaticPolicyBlockReason = reason
    fixture.automaticPolicyBlocks.set(1)
    mountImage(grid = grid)
    val desc = appString(descriptionRes)
    val caption = appString(captionRes)
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()
    }
    assertNoRetry()
    composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_download)).assertCountEquals(0)
    if (grid) {
        composeRule.onAllNodesWithText(caption).assertCountEquals(0)
    } else {
        composeRule.onNodeWithText(caption).assertIsDisplayed()
    }
    assertEquals(1, fixture.automaticDemands.get())
    assertEquals(0, fixture.explicitDemands.get())

    composeRule.onNodeWithContentDescription(desc).performClick()
    awaitSingleTransfer()
    composeRule.onAllNodesWithText(caption).assertCountEquals(0)
    composeRule.onAllNodesWithContentDescription(desc).assertCountEquals(0)
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    if (reason == PolicyBlockReasonFfi.SIZE_LIMIT) {
        assertEquals(1, fixture.retryDemands.get())
    } else {
        assertEquals(0, fixture.retryDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
    }
}

/** Verifies a newer allowing permission revision clears a retained policy block and resumes automatically. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyPermissionRevisionClearsPolicyBlock() {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
    applyPermissions()
    fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST
    fixture.automaticPolicyBlocks.set(1)
    mountImage(grid = false)
    val desc = appString(R.string.media_download_untrusted_host)
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()
    }
    composeRule.onNodeWithText(appString(R.string.media_download_external_server)).assertIsDisplayed()

    fixture.automaticPolicyBlockReason = null
    composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
    awaitSingleTransfer()
    composeRule.onAllNodesWithText(appString(R.string.media_download_external_server)).assertCountEquals(0)
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    awaitLoaded()
    assertEquals(2, fixture.automaticDemands.get())
}

/** Verifies recycling a Compose slot to another message never leaks the prior slot's retained policy block. */
internal fun ForegroundImageAutomaticAdmissionCoverageTest.verifyRecycledImageSlotClearsPolicyBlock() {
    setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
    applyPermissions()
    fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST
    fixture.automaticPolicyBlocks.set(1)
    var slotIndex by mutableIntStateOf(0)
    composeRule.setContent {
        WhiteNoiseTheme {
            MediaImageBubble(
                item =
                    localTimelineMessage(
                        timelineAppMessage(request(slotIndex).messageIdHex).copy(sender = "aa".repeat(32)),
                    ),
                reference = reference(slotIndex),
                attachmentIndex = 0,
                controller = controller,
                appState = fixture.state,
                onOpenConversationMedia = {},
                mine = false,
            )
        }
    }
    val hostDesc = appString(R.string.media_download_untrusted_host)
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(hostDesc).fetchSemanticsNodes().isNotEmpty()
    }
    composeRule.onNodeWithText(appString(R.string.media_download_external_server)).assertIsDisplayed()

    fixture.automaticPolicyBlockReason = null
    composeRule.runOnIdle { slotIndex = 1 }
    awaitSingleTransfer()
    composeRule.onAllNodesWithText(appString(R.string.media_download_external_server)).assertCountEquals(0)
    composeRule.onAllNodesWithContentDescription(hostDesc).assertCountEquals(0)
    composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
    composeRule.waitUntil(FOREGROUND_ADMISSION_WAIT_MILLIS) {
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(reference(1).fileName).fetchSemanticsNodes().isNotEmpty()
    }
}
