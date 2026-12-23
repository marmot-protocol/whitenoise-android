package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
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

    /** Opening review and backing out must be harmless. */
    @Test
    fun changedFingerprint() {
        render(PeerKeyNotice(observedPeerKey(), false))
        composeRule.onNodeWithText("Ada", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("peer.key.warning").captureRoboImage("src/test/snapshots/peer_key_changed.png")
        composeRule.onNodeWithText("Review").performClick()
        composeRule.onNodeWithText("new key fingerprint", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(decisions.isEmpty())
    }

    /** Even in large RTL text, held invites cannot hide the warning or silently accept a downgrade. */
    @Test
    fun missingProofInHeldInvite() {
        render(PeerKeyNotice(observedPeerKey().copy(observedPqKeyHashHex = null), true))
        composeRule.onNodeWithTag("peer.key.warning").captureRoboImage("src/test/snapshots/peer_key_held_rtl.png")
        composeRule.onNodeWithText("Dismiss").assertDoesNotExist()
        composeRule.onNodeWithText("Review").performClick()
        composeRule.onNodeWithText("without quantum-safe protection", substring = true).assertIsDisplayed()
        assertTrue(decisions.isEmpty())
    }

    /** A residual notice with no pin must describe only the observation and require explicit acceptance. */
    @Test
    fun unpinnedMissingObservationRequiresExplicitAcceptance() {
        val alert = observedPeerKey().copy(observedPqKeyHashHex = null, pinnedPqKeyHashHex = null)
        render(PeerKeyNotice(alert, false), name = " ")
        composeRule.onNodeWithText("Review").performClick()
        composeRule
            .onNodeWithText("didn’t see a quantum-safe key for this contact", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("previously had", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Retry checking keys").assertDoesNotExist()
        assertTrue(decisions.isEmpty())
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(PeerKeyDecision.CONFIRM), decisions)
    }

    /** Long, full-width names cannot displace the verification details on a narrow large-text screen. */
    @Test
    fun longNameKeepsVerificationReachable() {
        render(PeerKeyNotice(observedPeerKey(), true), "安".repeat(80))
        composeRule.onNodeWithText("安…", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Review").performClick()
        composeRule.onNodeWithText("A contact’s quantum-safe key changed").assertIsDisplayed()
        composeRule.onNodeWithText("npub1" + "a".repeat(58), substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("b".repeat(64), substring = true).assertIsDisplayed()
    }

    /** A missing profile must never attribute an alert to the inviter or interpolate an empty identity. */
    @Test
    fun unnamedPeerKeepsGenericTitle() {
        render(PeerKeyNotice(observedPeerKey(), false), "   ")
        composeRule.onNodeWithText("A contact’s quantum-safe key changed").assertIsDisplayed()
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
                        PeerKeyCard(notice, "npub1" + "a".repeat(58), false, false, name) { decisions += it }
                    }
                }
            }
        }
    }
}
