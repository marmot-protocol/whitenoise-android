package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListBatchCommand
import dev.ipf.whitenoise.android.state.ChatListBatchOutcome
import dev.ipf.whitenoise.android.state.ChatListBatchResult
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Test
import org.robolectric.annotation.Config

/** Icon-only actions stay reachable at compact widths and across the supported themes. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListSelectionBarScreenshotTest : ShotsComposeV2Test() {
    @Test fun multipleLight() = capture("selection_actions_multiple_light", bulk = true, departureLabel = LEAVE)

    @Test fun multipleDark() {
        capture("selection_actions_multiple_dark", dark = true, bulk = true, departureLabel = LEAVE)
    }

    @Test fun multipleAmoled() {
        capture("selection_actions_multiple_amoled", dark = true, amoled = true, bulk = true, departureLabel = LEAVE)
    }

    @Test fun single() = capture("selection_actions_single", single = true)

    /** Narrow screen still wraps every command into reachable rows. */
    @Test
    @Config(sdk = [36], qualifiers = NARROW_QUALIFIERS)
    fun narrow() = capture("selection_actions_narrow", bulk = true, departureLabel = LEAVE)

    /** Long labels and 200 percent text in right-to-left layout. */
    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun rtlLarge() {
        capture("selection_actions_rtl_large", bulk = true, rtl = true, large = true, departureLabel = LEAVE)
    }

    @Test fun groupDepartureLight() = capture("selection_actions_departure_light", departureLabel = LEAVE)

    @Test fun groupDepartureDark() = capture("selection_actions_departure_dark", dark = true, departureLabel = LEAVE)

    @Test fun groupDepartureAmoled() {
        capture("selection_actions_departure_amoled", dark = true, amoled = true, departureLabel = LEAVE)
    }

    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun groupDepartureLargeRtl() {
        capture("selection_actions_departure_large_rtl", rtl = true, large = true, departureLabel = LEAVE)
    }

    @Test fun directLocalDelete() {
        capture("selection_actions_direct_delete", departureLabel = R.string.delete_from_device)
    }

    @Test
    @Config(sdk = [36], qualifiers = NARROW_QUALIFIERS)
    fun groupDepartureNarrow() = capture("selection_actions_departure_narrow", single = true, departureLabel = LEAVE)

    /** #3310: a mixed selection offers its separate abandonment beside Leave and delete, in the light theme. */
    @Test fun abandonMixedLight() {
        capture("selection_actions_abandon_light", departureLabel = LEAVE, abandonLabel = ABANDON)
    }

    /** The several-chat abandonment on AMOLED keeps its destructive container distinct from the black surface. */
    @Test fun abandonAmoled() =
        capture(
            "selection_actions_abandon_amoled",
            dark = true,
            amoled = true,
            departureLabel = LEAVE,
            abandonLabel = ABANDON,
        )

    /** Several direct chats' abandonment at 200% text in RTL keeps both destructive actions reachable. */
    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun abandonDirectLargeRtl() =
        capture(
            "selection_actions_abandon_large_rtl",
            rtl = true,
            large = true,
            departureLabel = R.string.delete_from_device,
            abandonLabel = ABANDON,
        )

    /** #2925: Select all beyond the loaded rows hides delete and folder actions, light theme. */
    @Test fun beyondLoadedLight() = capture("selection_actions_beyond_loaded_light", beyondLoaded = true)

    /** #2925: the complete selection on AMOLED keeps both directions for unknown unloaded rows. */
    @Test fun beyondLoadedAmoled() {
        capture("selection_actions_beyond_loaded_amoled", dark = true, amoled = true, beyondLoaded = true)
    }

    /** #2925: the complete selection at 200 percent text in right-to-left layout. */
    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun beyondLoadedRtlLarge() {
        capture("selection_actions_beyond_loaded_rtl_large", rtl = true, large = true, beyondLoaded = true)
    }

    @Test fun partialBatchAmoled() {
        showBatchStatusDialog(ChatListBatchOutcome.SATISFIED)
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/selection_batch_partial_amoled.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = NARROW_QUALIFIERS)
    fun mixedRecoveryNarrow() = captureMixedRecovery("selection_batch_mixed_narrow")

    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun mixedRecoveryRtlLarge() = captureMixedRecovery("selection_batch_mixed_rtl_large", rtl = true, large = true)

    private fun captureMixedRecovery(
        name: String,
        rtl: Boolean = false,
        large: Boolean = false,
    ) {
        showBatchStatusDialog(ChatListBatchOutcome.UNCONFIRMED, rtl = rtl, large = large)
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (label in listOf(R.string.retry, R.string.chat_batch_check_results, R.string.close)) {
            composeRule.onNodeWithText(context.getString(label)).assertIsDisplayed()
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun showBatchStatusDialog(
        secondOutcome: ChatListBatchOutcome,
        rtl: Boolean? = null,
        large: Boolean = false,
    ) {
        composeRule.setFeatureShotContent(
            darkTheme = true,
            amoled = true,
            fontScale = if (large) 2f else 1f,
            rtl = rtl,
        ) {
            ChatListBatchStatusDialog(
                ChatListBatchCommand.EXCLUDE_FOLDER,
                3,
                3,
                ChatListBatchResult(
                    mapOf(
                        "one" to ChatListBatchOutcome.CHANGED,
                        "two" to secondOutcome,
                        "three" to ChatListBatchOutcome.FAILED,
                    ),
                ),
                true,
                {},
                {},
            )
        }
    }

    @Test fun recoveryLight() = captureRecovery("selection_recovery_light")

    @Test fun recoveryAmoled() = captureRecovery("selection_recovery_amoled", amoled = true)

    @Test
    @Config(sdk = [36], qualifiers = NARROW_QUALIFIERS)
    fun recoveryBusyNarrow() = captureRecovery("selection_recovery_busy_narrow", running = true)

    @Test
    @Config(sdk = [36], qualifiers = RTL_QUALIFIERS)
    fun recoveryRtlLarge() = captureRecovery("selection_recovery_rtl_large", amoled = true, rtl = true)

    private fun captureRecovery(
        name: String,
        amoled: Boolean = false,
        running: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setFeatureShotSurface(
            darkTheme = amoled,
            amoled = amoled,
            fontScale = if (rtl) 2f else 1f,
            rtl = rtl,
            modifier = Modifier.fillMaxSize(),
            useBackgroundColor = true,
        ) {
            ChatListBatchRecoveryControls(
                command = ChatListBatchCommand.MUTE,
                result =
                    ChatListBatchResult(
                        mapOf(
                            "changed" to ChatListBatchOutcome.CHANGED,
                            "failed" to ChatListBatchOutcome.FAILED,
                            "unknown" to ChatListBatchOutcome.UNCONFIRMED,
                        ),
                    ),
                current = true,
                running = running,
                onCheck = {},
                onRetry = {},
                onDismiss = {},
            )
        }
        composeRule.onNodeWithTag("chats.batchRecovery").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Captures the actual controls with deterministic eligibility and no account content. */
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        single: Boolean = false,
        bulk: Boolean = false,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        large: Boolean = false,
        departureLabel: Int? = null,
        abandonLabel: Int? = null,
        beyondLoaded: Boolean = false,
    ) {
        val both = bulk || beyondLoaded
        composeRule.setFeatureShotSurface(
            darkTheme = dark,
            amoled = amoled,
            fontScale = if (large) 2f else 1f,
            rtl = rtl,
            modifier = Modifier.fillMaxSize(),
        ) {
            ChatListSelectionControls(
                count =
                    when {
                        beyondLoaded -> BEYOND_LOADED_COUNT
                        single -> 1
                        else -> 4
                    },
                deleteLabel = stringResource(departureLabel ?: R.string.delete),
                archiveAction = ChatListBulkArchiveAction.Archive,
                actionsEnabled = true,
                allVisibleSelected = beyondLoaded,
                showMarkRead = single || both,
                showMarkUnread = both,
                showMovePinnedUp = false,
                showMovePinnedDown = false,
                onArchive = {},
                onDelete = {},
                onAddToFolder = {},
                onMarkRead = {},
                onMarkUnread = {},
                onSetMuted = {},
                onSetPinned = {},
                onMovePinned = {},
                onSelectAll = {},
                onDeselectAll = {},
                abandonLabel = abandonLabel?.let { stringResource(it) },
                showMute = single || both,
                showUnmute = both,
                showPin = single || both,
                showUnpin = both,
                onAlternateArchive = if (bulk) ({}) else null,
                onExcludeFromFolder = if (bulk) ({}) else null,
                onDeleteLocal = if (bulk) ({}) else null,
                showDelete = !beyondLoaded,
                showAddToFolder = !beyondLoaded,
            )
        }
        assertSelectionLabels(departureLabel, abandonLabel, beyondLoaded)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Icon-only actions expose their labels; a selection beyond loaded chats offers no folder action. */
    private fun assertSelectionLabels(
        departureLabel: Int?,
        abandonLabel: Int?,
        beyondLoaded: Boolean,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val selectAllLabel =
            context.getString(if (beyondLoaded) R.string.chat_list_deselect_all else R.string.chat_list_select_all)
        composeRule.onNodeWithText(selectAllLabel, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(selectAllLabel).assertIsDisplayed()
        if (beyondLoaded) {
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.chat_list_action_add_to_folder))
                .assertDoesNotExist()
        }
        departureLabel?.let { composeRule.onNodeWithContentDescription(context.getString(it)).assertIsDisplayed() }
        abandonLabel?.let { composeRule.onNodeWithContentDescription(context.getString(it)).assertIsDisplayed() }
    }

    private companion object {
        const val BEYOND_LOADED_COUNT = 120
        const val NARROW_QUALIFIERS = "en-w280dp-h700dp-mdpi"
        const val RTL_QUALIFIERS = "ar-ldrtl-w360dp-h780dp-mdpi"
        val LEAVE = R.string.leave_and_delete
        val ABANDON = R.string.chats_abandon_action
    }
}
