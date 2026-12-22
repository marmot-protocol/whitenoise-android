package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ReviewDemoProblem
import dev.ipf.whitenoise.android.state.ReviewDemoStage
import dev.ipf.whitenoise.android.state.ReviewDemoStatus
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Contract of Developer tools: the switch owns the debugging surfaces, Key packages never depends on it, and
 * the build facts are the ones this copy was made from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class DeveloperScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val developerModeWrites = mutableListOf<Boolean>()
    private val streamingDebugWrites = mutableListOf<Boolean>()
    private var diagnostics = 0
    private var keyPackages = 0
    private var quarantineOpens = 0
    private var backCount = 0

    /** The developer switch reports its new value once per tap. */
    @Test fun developerSwitchWritesItsNewValue() {
        render(developerMode = false)
        composeRule.onNodeWithTag("developer.mode.switch").assertIsOff().performClick()
        composeRule.runOnIdle { assertEquals(listOf(true), developerModeWrites) }
    }

    /** With developer mode off only the warning and the mode switch are listed under Debugging. */
    @Test fun debuggingSurfacesAppearOnlyWithDeveloperModeOn() {
        render(developerMode = false)
        composeRule.onNodeWithTag("developer.warning").assertExists()
        composeRule.onNodeWithTag("developer.mode.switch").assertIsOff()
        composeRule.onNodeWithTag("developer.streaming_debug").assertDoesNotExist()
        composeRule.onNodeWithTag("developer.diagnostics").assertDoesNotExist()
        composeRule.onNodeWithTag("developer.quarantined_groups").assertDoesNotExist()
    }

    /** With developer mode on both debugging rows appear and report their own actions. */
    @Test fun debuggingRowsReportTheirOwnActions() {
        render(developerMode = true, streamingDebug = true)
        scrollTo("developer.streaming_debug")
        composeRule.onNodeWithTag("developer.streaming_debug").assertIsOn().performClick()
        scrollTo("developer.diagnostics")
        composeRule.onNodeWithTag("developer.diagnostics").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(false), streamingDebugWrites)
            assertEquals(1, diagnostics)
        }
    }

    @Test fun quarantinedGroupsHasItsOwnDeveloperOnlyNavigationAndCount() {
        render(developerMode = true)
        scrollTo("developer.quarantined_groups")
        composeRule.onNodeWithText("Quarantined: 2").assertExists()
        composeRule.onNodeWithTag("developer.quarantined_groups").performClick()
        composeRule.runOnIdle {
            assertEquals(1, quarantineOpens)
            assertEquals(0, keyPackages)
            assertEquals(0, diagnostics)
        }
    }

    /** Key packages is a recovery destination, so it stays reachable while developer mode is off. */
    @Test fun keyPackagesStaysReachableWithDeveloperModeOff() {
        render(developerMode = false)
        scrollTo("developer.demo.action")
        composeRule.onNodeWithTag("developer.demo.action").assertExists()
        scrollTo("developer.key_packages.row")
        composeRule.onNodeWithTag("developer.key_packages.row").performClick()
        composeRule.runOnIdle { assertEquals(1, keyPackages) }
    }

    /** Key packages opens the page, and every warning sits with the controls it is about. */
    @Test fun keyPackagesComesFirstAndTheWarningSitsWithDebugging() {
        render(developerMode = true, streamingDebug = true)
        composeRule.onNodeWithTag("developer.key_packages.row").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.key_packages_settings_subtitle)).assertIsDisplayed()
        val tops =
            listOf("developer.key_packages", "developer.warning", "developer.mode")
                .map { composeRule.onNodeWithTag(it).getBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
        val debugging = composeRule.onNodeWithText(app.getString(R.string.developer_debugging)).getBoundsInRoot().top
        assertTrue("Debugging must label the warning", debugging > tops[0] && debugging < tops[1])
        scrollTo("developer.demo")
        val demoWarning = composeRule.onNodeWithTag("developer.demo.warning").assertIsDisplayed().getBoundsInRoot()
        assertTrue(demoWarning.bottom <= composeRule.onNodeWithTag("developer.demo").getBoundsInRoot().top)
    }

    /** The About group states the version, build number and MarmotKit revision of this build. */
    @Test fun buildFactsAreShownForThisBuild() {
        render(developerMode = false)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasText("0a5ab20"))
        composeRule.onNodeWithText(app.getString(R.string.about_version)).assertExists()
        composeRule.onNodeWithText("1.4.0").assertExists()
        composeRule.onNodeWithText("140").assertExists()
        composeRule.onNodeWithText("0a5ab20").assertExists()
    }

    /** Back returns to Settings through the caller. */
    @Test fun backInvokesTheCallerOncePerTap() {
        render(developerMode = false)
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.runOnIdle { assertEquals(1, backCount) }
    }

    /** Turning developer mode off hides debug controls without resetting the independently stored debug switch. */
    @Test fun togglingModePreservesStreamingAndKeyPackageRecovery() {
        val enabled = mutableStateOf(false)
        val streaming = mutableStateOf(true)
        composeRule.setUiOtherContent {
            DeveloperContent(
                developerMode = enabled.value,
                streamingDebug = streaming.value,
                build = DeveloperBuildFacts("1.4.0", "140", "0a5ab20"),
                onDeveloperModeChange = { enabled.value = it },
                onStreamingDebugChange = {
                    streaming.value = it
                    streamingDebugWrites += it
                },
                onBack = {},
                onOpenDiagnostics = {},
                onOpenKeyPackages = { keyPackages++ },
            )
        }
        composeRule.onNodeWithTag("developer.mode.switch").performClick()
        scrollTo("developer.streaming_debug")
        composeRule.onNodeWithTag("developer.streaming_debug").assertIsOn()
        scrollTo("developer.mode.switch")
        composeRule.onNodeWithTag("developer.mode.switch").performClick()
        composeRule.onNodeWithTag("developer.streaming_debug").assertDoesNotExist()
        scrollTo("developer.key_packages.row")
        composeRule.onNodeWithTag("developer.key_packages.row").performClick()
        scrollTo("developer.mode.switch")
        composeRule.onNodeWithTag("developer.mode.switch").performClick()
        scrollTo("developer.streaming_debug")
        composeRule.onNodeWithTag("developer.streaming_debug").assertIsOn()
        composeRule.runOnIdle {
            assertEquals(emptyList<Boolean>(), streamingDebugWrites)
            assertEquals(1, keyPackages)
        }
    }

    /** The production wrapper writes developer mode while retaining the separately persisted streaming choice. */
    @Test fun productionWrapperPreservesIndependentStreamingPreference() {
        app
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            UiOtherFixtures.appState(app, "alice", draftStore = DraftStore.forContext(app))
        appState.updateDeveloperMode(true)
        appState.updateStreamingDebugMode(true)
        composeRule.setUiOtherContent {
            DeveloperScreen(
                appState,
                onBack = {},
                onOpenDiagnostics = {},
                onOpenKeyPackages = {},
                onOpenQuarantinedGroups = {},
            )
        }
        composeRule.onNodeWithTag("developer.mode.switch").assertIsOn().performClick()
        composeRule.runOnIdle {
            assertEquals(false, appState.developerMode)
            assertEquals(true, appState.streamingDebugMode)
        }
        composeRule.onNodeWithTag("developer.mode.switch").performClick()
        scrollTo("developer.streaming_debug")
        composeRule.onNodeWithTag("developer.streaming_debug").assertIsOn()
    }

    /** Staging builds retain their variant badge beside the build facts. */
    @Test fun stagingBuildRetainsItsBadge() {
        render(developerMode = false, staging = true)
        scrollTo("developer.staging")
        composeRule.onNodeWithText(app.getString(R.string.settings_staging_badge)).assertExists()
    }

    /** Normal builds never advertise staging. */
    @Test fun normalBuildDoesNotShowAStagingBadge() {
        render(developerMode = false)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasText("0a5ab20"))
        composeRule.onNodeWithTag("developer.staging").assertDoesNotExist()
    }

    @Test fun demoConfirmationAndClearRequireSeparateActions() {
        var starts = 0
        var clears = 0
        composeRule.setUiOtherContent {
            DeveloperContent(
                developerMode = false,
                streamingDebug = false,
                build = DeveloperBuildFacts("1.4.0", "140", "0a5ab20"),
                onDeveloperModeChange = {},
                onStreamingDebugChange = {},
                onBack = {},
                onOpenDiagnostics = {},
                onOpenKeyPackages = {},
                demoStatus = ReviewDemoStatus.Idle,
                demoAvailable = true,
                demoHasSavedSetup = true,
                onStartDemo = { starts++ },
                onClearDemo = { clears++ },
            )
        }
        scrollTo("developer.demo.action")
        composeRule.onNodeWithTag("developer.demo.action").performClick()
        composeRule.runOnIdle { assertEquals(0, starts) }
        composeRule.onNodeWithTag("developer.demo.confirm").performClick()
        composeRule.runOnIdle { assertEquals(1, starts) }
        scrollTo("developer.demo.clear")
        composeRule.onNodeWithTag("developer.demo.clear").performClick()
        composeRule.runOnIdle { assertEquals(0, clears) }
        composeRule.onNodeWithTag("developer.demo.clear.confirm").performClick()
        composeRule.runOnIdle { assertEquals(1, clears) }
    }

    @Test fun demoExplainsWhyAnUnavailableAccountCannotStart() {
        composeRule.setUiOtherContent {
            DeveloperContent(
                developerMode = false,
                streamingDebug = false,
                build = DeveloperBuildFacts("1.4.0", "140", "0a5ab20"),
                onDeveloperModeChange = {},
                onStreamingDebugChange = {},
                onBack = {},
                onOpenDiagnostics = {},
                onOpenKeyPackages = {},
                demoStatus = ReviewDemoStatus.Idle,
                demoAvailable = false,
            )
        }
        scrollTo("developer.demo.action")
        composeRule.onNodeWithTag("developer.demo.action").assertIsNotEnabled()
        composeRule.onNodeWithText(app.getString(R.string.review_demo_unavailable)).assertExists()
    }

    @Test fun runningDemoDisablesRepeatedStartAndReadyDemoOpensOnce() {
        val status = mutableStateOf<ReviewDemoStatus>(ReviewDemoStatus.Running(ReviewDemoStage.VerifyingDelivery))
        var openings = 0
        composeRule.setUiOtherContent {
            DeveloperContent(
                developerMode = false,
                streamingDebug = false,
                build = DeveloperBuildFacts("1.4.0", "140", "0a5ab20"),
                onDeveloperModeChange = {},
                onStreamingDebugChange = {},
                onBack = {},
                onOpenDiagnostics = {},
                onOpenKeyPackages = {},
                demoStatus = status.value,
                demoAvailable = true,
                demoHasSavedSetup = true,
                onOpenDemo = { openings++ },
            )
        }
        scrollTo("developer.demo.action")
        composeRule.onNodeWithTag("developer.demo.action").assertIsNotEnabled()
        composeRule.runOnIdle { status.value = ReviewDemoStatus.Ready("original", "group") }
        composeRule.onNodeWithTag("developer.demo.action").performClick()
        composeRule.runOnIdle { assertEquals(1, openings) }
        composeRule.runOnIdle {
            status.value = ReviewDemoStatus.Failed(ReviewDemoStage.Preparing, ReviewDemoProblem.InvalidCheckpoint)
        }
        composeRule.onNodeWithTag("developer.demo.action").assertIsNotEnabled()
        scrollTo("developer.demo.clear")
        composeRule.onNodeWithTag("developer.demo.clear").assertExists()
    }

    /** Brings a lazy row into the compact viewport before interaction. */
    private fun scrollTo(tag: String) {
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag(tag))
    }

    /** Renders caller-owned production values without mocking the shared row controls. */
    private fun render(
        developerMode: Boolean,
        streamingDebug: Boolean = false,
        staging: Boolean = false,
    ) {
        composeRule.setUiOtherContent {
            DeveloperContent(
                developerMode = developerMode,
                streamingDebug = streamingDebug,
                build = DeveloperBuildFacts("1.4.0", "140", "0a5ab20", staging),
                onDeveloperModeChange = { developerModeWrites += it },
                onStreamingDebugChange = { streamingDebugWrites += it },
                onBack = { backCount++ },
                onOpenDiagnostics = { diagnostics++ },
                onOpenKeyPackages = { keyPackages++ },
                onOpenQuarantinedGroups = { quarantineOpens++ },
                quarantineSummary = "Quarantined: 2",
            )
        }
    }
}
