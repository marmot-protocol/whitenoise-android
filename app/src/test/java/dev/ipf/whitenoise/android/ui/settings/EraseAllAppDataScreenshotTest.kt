package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.RelayFailureFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.state.EraseAllOutcome
import dev.ipf.whitenoise.android.state.ErasedAccount
import dev.ipf.whitenoise.android.state.wipeReport
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Erase all app data (#3661): the Settings home row, explanation sheet, typed confirmation, and both outcome sheets
 * in light, AMOLED and large RTL text.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class EraseAllAppDataScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The destructive row follows Sign Out on Settings home. */
    @Test
    fun rowLight() = captureRow("light", Look.Light)

    /** The row on AMOLED black. */
    @Test
    fun rowAmoled() = captureRow("amoled", Look.Amoled)

    /** The sheet lists every kind of data that goes, and what stays. */
    @Test
    fun sheetLight() = captureSheet("sheet_light", Look.Light) { EraseAllAppDataSheet(onConfirm = {}, onDismiss = {}) }

    /** The sheet wraps on AMOLED at 200% RTL text. */
    @Test
    fun sheetAmoledLargeRtl() =
        captureSheet("sheet_amoled_large_rtl", Look.AmoledLargeRtl) {
            EraseAllAppDataSheet(onConfirm = {}, onDismiss = {})
        }

    /** The typed confirmation keeps Erase disabled until ERASE is typed. */
    @Test
    fun confirmationLight() = captureConfirmation("confirm_light", Look.Light)

    /** The confirmation on AMOLED at 200% RTL text. */
    @Test
    fun confirmationAmoledLargeRtl() = captureConfirmation("confirm_amoled_large_rtl", Look.AmoledLargeRtl)

    /** A kept account is named as still on this device, with a retry. */
    @Test
    fun keptAccountsLight() =
        captureSheet("kept_light", Look.Light) {
            EraseAllKeptAccountsSheet(outcome = keptOutcome, onRetry = {}, onDismiss = {})
        }

    /** Every account gone with relay cleanup unfinished and linked devices not reached: the sheet names both. */
    @Test
    fun cleanupIssuesAmoled() =
        captureSheet("cleanup_issues_amoled", Look.Amoled) {
            EraseAllCleanupSheet(outcome = cleanupOutcome, onFinish = {})
        }

    private enum class Look(
        val dark: Boolean,
        val amoled: Boolean,
        val fontScale: Float,
        val direction: LayoutDirection,
    ) {
        Light(false, false, 1f, LayoutDirection.Ltr),
        Amoled(true, true, 1f, LayoutDirection.Ltr),
        AmoledLargeRtl(true, true, 2f, LayoutDirection.Rtl),
    }

    private fun show(
        look: Look,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides look.direction) {
                WhiteNoiseTheme(
                    darkTheme = look.dark,
                    amoled = look.amoled,
                    fontScale = look.fontScale,
                    content = content,
                )
            }
        }
    }

    private fun captureRow(
        name: String,
        look: Look,
    ) {
        show(look) {
            SettingsHomeContent(
                state = settingsHomeState(hasActiveAccount = true, selfUpdateEnabled = false),
                account = SettingsHomeAccount("Alice", "npub1alice…9x2k", "alice-account-id", pictureUrl = null),
                profileCount = 1,
                appUpdateInfo =
                    AppUpdateInfo(
                        installedVersion = "2026.11.17",
                        latestVersion = null,
                        checkedAtMillis = null,
                        dismissedVersion = null,
                        releasesBehind = null,
                    ),
                versionName = "2026.11.17",
                onBack = {},
                onOpenShareConnect = {},
                onAddProfile = {},
                onSwitchProfile = {},
                onOpenDetail = {},
                onAppUpdateAction = {},
            )
        }
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag(ERASE_ALL_APP_DATA_TAG))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ERASE_ALL_APP_DATA_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/erase_all_app_data_row_$name.png")
    }

    /** Renders a sheet on a paused clock so its entry motion settles deterministically, then records the screen. */
    private fun captureSheet(
        name: String,
        look: Look,
        sheet: @Composable () -> Unit,
    ) {
        composeRule.mainClock.autoAdvance = false
        show(look, sheet)
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        captureScreenRoboImage("src/test/snapshots/erase_all_app_data_$name.png")
    }

    private fun captureConfirmation(
        name: String,
        look: Look,
    ) {
        composeRule.mainClock.autoAdvance = false
        val ui = EraseAllAppDataUiState().apply { confirm = true }
        show(look) { EraseAllAppDataFlow(ui = ui, onConfirmed = {}) }
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        composeRule.onNodeWithTag(ERASE_ALL_APP_DATA_CONFIRM_TAG).assertIsNotEnabled()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/erase_all_app_data_$name.png")
    }

    private companion object {
        const val SETTLE_MILLIS = 1_000L

        fun outcome(relayFailure: Boolean = false) =
            WipeOutcomeFfi(
                groupsLeft = 3u,
                groupLeaveFailures = emptyList(),
                keyPackagesDeleted = if (relayFailure) 0u else 2u,
                keyPackageFailures =
                    if (relayFailure) listOf(RelayFailureFfi("wss://relay.example.com", "timed out")) else emptyList(),
                localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                groupsLeftToSiblings = 0u,
                siblingsNotReached = relayFailure,
            )

        val keptOutcome =
            EraseAllOutcome(
                accounts =
                    listOf(
                        ErasedAccount("a", "Alice", erased = true, report = wipeReport(outcome())),
                        ErasedAccount("b", "Bob", erased = false, report = null),
                    ),
                accountsRemain = true,
            )

        val cleanupOutcome =
            EraseAllOutcome(
                accounts =
                    listOf(
                        ErasedAccount("a", "Alice", erased = true, report = wipeReport(outcome(relayFailure = true))),
                    ),
                accountsRemain = false,
            )
    }
}
