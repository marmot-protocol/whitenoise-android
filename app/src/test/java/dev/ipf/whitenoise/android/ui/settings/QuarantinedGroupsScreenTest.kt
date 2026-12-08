package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.QuarantineRecoveryOutcome
import dev.ipf.whitenoise.android.state.QuarantinedGroupRow
import dev.ipf.whitenoise.android.state.QuarantinedGroupsUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.settingsChain
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class QuarantinedGroupsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun restoredRecoveryRouteRedirectsWhenDeveloperModeIsDisabled() {
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "fixture",
            )
        state.updateDeveloperMode(false)
        val destinations = mutableListOf<SettingsDetail?>()
        compose.setContent {
            WhiteNoiseTheme {
                SettingsScreen(
                    appState = state,
                    onBackToChats = {},
                    onOpenDiagnostics = {},
                    onOpenSupportChat = {},
                    stack = settingsChain(SettingsDetail.QuarantinedGroups),
                    onStackChange = { destinations += it.last().detail },
                    homeViewport = SettingsHomeViewport.Top,
                    onHomeViewportChange = {},
                )
            }
        }
        compose.runOnIdle { assertEquals(listOf(SettingsDetail.Developer), destinations) }
        compose.onNodeWithTag("quarantine.list").assertDoesNotExist()
    }

    @Test fun unavailableDoesNotClaimAnEmptyInventory() {
        content(QuarantinedGroupsUiState(available = false))
        compose.onNodeWithTag("quarantine.refresh").assertIsNotEnabled()
        compose.onNodeWithTag("quarantine.empty").assertDoesNotExist()
    }

    @Test fun loadedEmptyIsVisibleAndRefreshCallsOnlyTheReadAction() {
        var refreshes = 0
        content(QuarantinedGroupsUiState(loaded = true), refresh = { refreshes++ })
        compose.onNodeWithTag("quarantine.empty").assertIsDisplayed()
        compose.onNodeWithTag("quarantine.refresh").performClick()
        assertEquals(1, refreshes)
    }

    @Test fun sanitizedErrorOffersRefreshWithoutAnEmptyClaim() {
        var refreshes = 0
        content(QuarantinedGroupsUiState(loadFailed = true), refresh = { refreshes++ })
        compose.onNodeWithTag("quarantine.error").assertIsDisplayed()
        compose.onNodeWithTag("quarantine.empty").assertDoesNotExist()
        compose.onNodeWithTag("quarantine.refresh").performClick()
        assertEquals(1, refreshes)
    }

    @Test fun recoveryShowsOnlyShortIdAndPassesTheNativeIdToTheAction() {
        val id = "0123456789abcdef".repeat(4)
        val actions = mutableListOf<String>()
        content(
            QuarantinedGroupsUiState(
                loaded = true,
                rows = listOf(QuarantinedGroupRow(id, AppGroupHydrationQuarantineReasonFfi.GROUP_RECORD_LOAD_FAILED)),
            ),
            recover = actions::add,
        )
        compose.onNodeWithText("Group ${IdentityFormatter.short(id)}", substring = true).assertIsDisplayed()
        compose.onNodeWithText(id, substring = true).assertDoesNotExist()
        compose.onNodeWithTag("quarantine.recover").performClick()
        assertEquals(listOf(id), actions)
    }

    /** A failed rewind restore names the group and asks for a force stop or reboot, with no Retry that cannot help. */
    @Test fun rewindRestoreFailureOffersRestartGuidanceInsteadOfRetry() {
        val id = "c".repeat(64)
        val actions = mutableListOf<String>()
        content(
            QuarantinedGroupsUiState(
                loaded = true,
                rows = listOf(QuarantinedGroupRow(id, AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED)),
            ),
            recover = actions::add,
        )
        compose.onNodeWithTag("quarantine.reopen").assertIsDisplayed()
        compose.onNodeWithText("Group ${IdentityFormatter.short(id)}").assertIsDisplayed()
        compose
            .onNodeWithText("force stop White Noise in Android settings or restart your phone", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithTag("quarantine.recover").assertDoesNotExist()
        compose.onNodeWithText("Retry recovery").assertDoesNotExist()
        assertEquals(emptyList<String>(), actions)
    }

    /** Recovery is offered only when the current account session can retry validation. */
    @Test fun retryAvailabilityMatchesEachReason() {
        val expected =
            mapOf(
                AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED to true,
                AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_GROUP_MISSING to true,
                AppGroupHydrationQuarantineReasonFfi.MEMBER_VALIDATION_FAILED to true,
                AppGroupHydrationQuarantineReasonFfi.GROUP_RECORD_LOAD_FAILED to true,
                AppGroupHydrationQuarantineReasonFfi.PENDING_COMMIT_RECOVERY_FAILED to true,
                AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED to false,
                AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE to false,
            )
        assertEquals(AppGroupHydrationQuarantineReasonFfi.entries.toSet(), expected.keys)
        expected.forEach { (reason, retryable) -> assertEquals(reason.name, retryable, quarantineRetryable(reason)) }
    }

    /** Unsupported encryption gets its own guidance on the screen without a recovery action. */
    @Test fun unsupportedEncryptionShowsGuidanceWithoutRetry() {
        val row = QuarantinedGroupRow("a".repeat(64), AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE)
        content(QuarantinedGroupsUiState(loaded = true, rows = listOf(row)))
        compose
            .onNodeWithText("This version of White Noise does not support this group’s encryption.")
            .assertIsDisplayed()
        compose.onNodeWithTag("quarantine.recover").assertDoesNotExist()
    }

    @Test fun activeRecoveryDisablesBothRefreshAndAnotherRetry() {
        val row = QuarantinedGroupRow("a".repeat(64), AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED)
        content(QuarantinedGroupsUiState(loaded = true, rows = listOf(row), recoveringGroup = row.groupId))
        compose.onNodeWithTag("quarantine.refresh").assertIsNotEnabled()
        compose.onNodeWithTag("quarantine.recover").assertIsNotEnabled()
    }

    @Test fun recoveredOutcomeAndReloadFailureRemainVisibleTogether() {
        content(
            QuarantinedGroupsUiState(
                loaded = true,
                loadFailed = true,
                outcome = QuarantineRecoveryOutcome.Recovered,
            ),
        )
        compose.onNodeWithTag("quarantine.outcome").assertIsDisplayed()
        compose.onNodeWithTag("quarantine.error").assertIsDisplayed()
        compose.onNodeWithTag("quarantine.empty").assertDoesNotExist()
    }

    private fun content(
        state: QuarantinedGroupsUiState,
        refresh: () -> Unit = {},
        recover: (String) -> Unit = {},
    ) {
        compose.setContent { WhiteNoiseTheme { QuarantinedGroupsContent(state, {}, refresh, recover) } }
    }
}
