package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** A warning offers a separate review step. Cancel and hiding never implicitly grant trust. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PeerKeyWarningScreenshotTest : ShotsComposeTest() {
    private val decisions = mutableListOf<PeerKeyDecision>()

    /** A held changed-key alert asks directly whether the contact confirmed on another channel. */
    @Test
    fun changedKeyOnHeldInviteRequiresDirectConfirmation() {
        render(PeerKeyNotice(observedPeerKey(), true))
        composeRule.onAllNodesWithText("Ada", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("Compare keys").assertDoesNotExist()
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Before confirming, ask", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Developer tools", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("b".repeat(64), substring = true).assertDoesNotExist()
        composeRule.onNodeWithText(IdentityFormatter.short(NPUB)).assertExists()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeRule.onNodeWithText("Yes, they confirmed").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/peer_key_compare_dialog.png")
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(decisions.isEmpty())
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(PeerKeyDecision.CONFIRM), decisions)
    }

    /** A non-blocking changed key stays a quiet inline row whose dialog only hides and never confirms. */
    @Test
    fun hidingAChangedKeyAsksFirst() {
        render(PeerKeyNotice(observedPeerKey(), false))
        composeRule.onNodeWithText("encryption key changed. Tap for details.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.warning").captureRoboImage("src/test/snapshots/peer_key_changed.png")
        composeRule.onNodeWithTag("peer.key.warning").performClick()
        composeRule.onNodeWithText("Encryption key changed").assertIsDisplayed()
        composeRule.onNodeWithText("This can happen if", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Hiding this doesn’t accept the new key.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(IdentityFormatter.short(NPUB)).assertExists()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/peer_key_changed_hide_dialog.png")
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(decisions.isEmpty())
        composeRule.onNodeWithTag("peer.key.warning").performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(PeerKeyDecision.DISMISS), decisions)
    }

    /** A missing key leaves nothing to accept, so its notice hides with one tap. */
    @Test
    fun hidingAMissingKeyNeedsNoQuestion() {
        render(PeerKeyNotice(observedPeerKey().copy(observedPqKeyHashHex = null), false))
        composeRule.onNodeWithText("Hide").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(listOf(PeerKeyDecision.DISMISS), decisions)
    }

    /** Even in large RTL text, a notice that holds an invite can't be hidden or accepted from the card itself. */
    @Test
    fun missingKeyOnHeldInvite() {
        render(PeerKeyNotice(observedPeerKey().copy(observedPqKeyHashHex = null), true))
        composeRule.onNodeWithTag("peer.key.warning").captureRoboImage("src/test/snapshots/peer_key_held_rtl.png")
        composeRule.onNodeWithText("Hide").assertDoesNotExist()
        composeRule.onNodeWithText("Continue anyway").assertDoesNotExist()
        composeRule.onNodeWithText("Details").performClick()
        composeRule
            .onNode(hasAnyAncestor(isDialog()) and hasText("Ask if they added a device", substring = true))
            .assertExists()
        composeRule.onNodeWithText("Continue anyway").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(PeerKeyDecision.CONFIRM), decisions)
    }

    /** In a chat the user is already in there is nothing to accept, so hiding must never send an acceptance. */
    @Test
    fun missingKeyInAChatCanOnlyBeHidden() {
        val alert = observedPeerKey().copy(observedPqKeyHashHex = null, pinnedPqKeyHashHex = null)
        render(PeerKeyNotice(alert, false), name = " ")
        composeRule.onNodeWithText("Details").performClick()
        composeRule
            .onNode(hasAnyAncestor(isDialog()) and hasText("Still encrypted, not yet quantum-safe", substring = true))
            .assertExists()
        composeRule.onNodeWithText("Ask if they added a device", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Continue anyway").assertDoesNotExist()
        assertTrue(decisions.isEmpty())
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(PeerKeyDecision.DISMISS), decisions)
    }

    /** Long, full-width names cannot displace the confirmation actions on a narrow large-text screen. */
    @Test
    fun longNameKeepsTheKeyReachable() {
        render(PeerKeyNotice(observedPeerKey(), true), "安".repeat(80))
        composeRule.onAllNodesWithText("安…", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Yes, they confirmed").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
    }

    /** A missing profile must never attribute an alert to the inviter or interpolate an empty identity. */
    @Test
    fun unnamedPeerKeepsGenericTitle() {
        render(PeerKeyNotice(observedPeerKey(), false), "   ")
        composeRule.onNodeWithTag("peer.key.warning").assertIsDisplayed()
        composeRule.onNodeWithText("\u2068\u2069", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("contact", substring = true, ignoreCase = true).assertExists()
    }

    /** Quiet inline notice renders on pure-black AMOLED with outline instead of a red error card. */
    @Test
    fun changedKeyInlineNoticeAmoled() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                Surface {
                    PeerKeyCard(PeerKeyNotice(observedPeerKey(), false), NPUB, false, false, "Ada") {
                        decisions += it
                    }
                }
            }
        }
        composeRule.onNodeWithText("encryption key changed. Tap for details.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.warning").captureRoboImage("src/test/snapshots/peer_key_changed_amoled.png")
    }

    /** Quiet inline notice keeps showing the changed-key warning and Retry on update failure. */
    @Test
    fun changedKeyInlineNoticeFailureKeepsWarningAndOffersRetry() {
        var retries = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                Surface {
                    PeerKeyCard(
                        notice = PeerKeyNotice(observedPeerKey(), false),
                        npub = NPUB,
                        busy = false,
                        failed = true,
                        contactName = "Ada",
                        onRetry = { retries++ },
                    ) { decisions += it }
                }
            }
        }
        composeRule.onNodeWithText("Ada", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("encryption key changed", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Couldn’t update this notice.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** Exhausted key-check failures explain what happened alongside the retry control in light theme. */
    @Test
    fun readFailureCalloutLight() {
        var retried = 0
        renderReadFailure(checking = false, darkTheme = false, rtl = false, fontScale = 1f) { retried++ }
        composeRule.onNodeWithText("Couldn’t check keys").assertIsDisplayed()
        composeRule.onNodeWithText("Retry checking keys").assertIsDisplayed().performClick()
        assertTrue(retried == 1)
        composeRule.onNodeWithTag("peer.key.read.failed").captureRoboImage(
            "src/test/snapshots/peer_key_read_failed_light.png",
        )
    }

    /** Exhausted key-check failures stay readable and actionable in dark large-font RTL layout. */
    @Test
    fun readFailureCalloutDarkLargeRtl() {
        renderReadFailure(checking = false, darkTheme = true, rtl = true, fontScale = 1.5f) {}
        composeRule.onNodeWithText("Couldn’t check keys").assertIsDisplayed()
        composeRule.onNodeWithText("Retry checking keys").assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.read.failed").captureRoboImage(
            "src/test/snapshots/peer_key_read_failed_dark_rtl.png",
        )
    }

    /** Explicit manual retry replaces the button with concise progress until the read settles. */
    @Test
    fun readFailureRetryingLight() {
        renderReadFailure(checking = true, darkTheme = false, rtl = false, fontScale = 1f) {}
        composeRule.onNodeWithText("Checking keys…").assertIsDisplayed()
        composeRule.onNodeWithText("Retry checking keys").assertDoesNotExist()
        composeRule.onNodeWithTag("peer.key.read.failed").captureRoboImage(
            "src/test/snapshots/peer_key_read_retrying_light.png",
        )
    }

    /** Renders the exhausted key-check recovery callout with deterministic theme, direction, and text scale. */
    private fun renderReadFailure(
        checking: Boolean,
        darkTheme: Boolean,
        rtl: Boolean,
        fontScale: Float,
        onRetry: () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    Surface {
                        PeerKeyReadFailureCallout(checking = checking, onRetry = onRetry)
                    }
                }
            }
        }
    }

    /** Use the production card with a deterministic disposable identity. */
    private fun render(
        notice: PeerKeyNotice,
        name: String = "Ada",
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = notice.held) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (notice.held) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, if (notice.held) 1.5f else 1f),
                ) {
                    Surface {
                        PeerKeyCard(notice, NPUB, false, false, name) { decisions += it }
                    }
                }
            }
        }
    }

    private companion object {
        val NPUB = "npub1" + "a".repeat(58)
    }
}
