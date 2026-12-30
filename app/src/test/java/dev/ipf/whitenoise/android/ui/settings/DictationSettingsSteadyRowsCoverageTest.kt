package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsSettingsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.setScaledSurface
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** Dictation settings must not move its rows while it checks which speech apps this device has. */
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class DictationSettingsSteadyRowsCoverageTest : ShotsComposeV2Test() {
    private val lifecycleOwner =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
    private val laterVisits = mutableListOf<Visit>()
    private var visit by mutableStateOf(Visit(osttInstalled = true))

    /** Lets every held package check finish so no worker thread outlives its test. */
    @After
    fun releaseHeldChecks() = laterVisits.forEach { it.packageCheck.countDown() }

    /** A missing app is recommended even while provider discovery is still running. */
    @Test
    fun recommendationDoesNotWaitForProviderDiscovery() {
        openFirstVisit(offlineProvider = false)
        composeRule.onAllNodesWithTag(RECOMMENDATION).assertCountEquals(0)

        reopen(Visit(osttInstalled = false))

        composeRule.waitUntil { isShown(hasTestTag(RECOMMENDATION)) }
        composeRule.onAllNodes(explainer).assertCountEquals(0)
    }

    /** The next visit starts from the last result, so nothing is inserted above the rows once its checks end. */
    @Test
    fun nextVisitStartsFromTheLastResultAndKeepsRowsInPlace() {
        openFirstVisit(offlineProvider = false)
        val missing = Visit(osttInstalled = false)
        reopen(missing)
        finish(missing, offlineProvider = false)
        composeRule.onNodeWithTag(RECOMMENDATION).assertExists()

        val held = Visit(osttInstalled = false, holdPackageCheck = true)
        reopen(held)

        composeRule.onNodeWithTag(RECOMMENDATION).assertExists()
        val top = preferencesTop()
        held.packageCheck.countDown()
        finish(held, offlineProvider = false)
        assertEquals(top, preferencesTop())
    }

    /** Coming back to the app checks again; the unconfirmed privacy text is hidden but its space stays. */
    @Test
    fun recheckOnResumeKeepsRowsInPlaceWithoutAnUnconfirmedPrivacyClaim() {
        openFirstVisit(offlineProvider = true)
        val top = preferencesTop()

        composeRule.runOnIdle {
            lifecycleOwner.lifecycle.currentState = Lifecycle.State.STARTED
            lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        composeRule.waitUntil { !isShown(explainer) }

        assertEquals(top, preferencesTop())
        finish(visit, offlineProvider = true)
        assertEquals(top, preferencesTop())
    }

    /** Opens the page with the app installed and finishes its checks, whatever an earlier test left behind. */
    private fun openFirstVisit(offlineProvider: Boolean) {
        val appState = ShotsSettingsFixtures.settingsAppState()
        lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
        composeRule.setScaledSurface(modifier = Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val current = visit
                key(current) {
                    DictationSettingsScreen(
                        appState = appState,
                        onBack = {},
                        isOfflineSpeechToTextInstalled = current.checkPackage,
                        resolveOfflineProvider = { _, _ -> current.discovery.receive() },
                    )
                }
            }
        }
        finish(visit, offlineProvider)
    }

    /** Replaces the page with a fresh one, as leaving and opening it again does. */
    private fun reopen(next: Visit) {
        laterVisits += next
        composeRule.runOnIdle { visit = next }
        composeRule.waitForIdle()
    }

    /** Ends provider discovery for [target] and waits until the page shows the matching privacy text. */
    private fun finish(
        target: Visit,
        offlineProvider: Boolean,
    ) {
        target.discovery.trySend(offlineProvider)
        composeRule.waitUntil { isShown(explainer) }
        composeRule.waitForIdle()
    }

    /** Whether the page shows and announces [node]. */
    private fun isShown(node: SemanticsMatcher) = composeRule.onAllNodes(node).fetchSemanticsNodes().isNotEmpty()

    /** Where the first group of settings starts. */
    private fun preferencesTop(): Dp = composeRule.onNodeWithTag(PREFERENCES).getUnclippedBoundsInRoot().top

    /** One opening of the page, with both device checks under the test's control. */
    private class Visit(
        private val osttInstalled: Boolean,
        holdPackageCheck: Boolean = false,
    ) {
        val packageCheck = CountDownLatch(if (holdPackageCheck) 1 else 0)
        val discovery = Channel<Boolean>(Channel.UNLIMITED)

        /** Answers once the test lets the check finish; one instance, so recomposing never restarts the checks. */
        val checkPackage: (Context) -> Boolean = {
            packageCheck.await()
            osttInstalled
        }
    }

    private companion object {
        const val RECOMMENDATION = "dictation.ostt_recommendation.group"
        const val PREFERENCES = "dictation.preferences.group"

        /** Either privacy text. */
        val explainer = hasText("stays in the draft.", substring = true)
    }
}
