package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.GroupRosterRefreshEvent
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A cold or cross-account notification open starts an unnamed DM with no member snapshot and no window
 * title. The header stays blank until a name is known; only a settled roster without a peer reads
 * "Unknown" (#5791).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationHeaderUnresolvedTitleTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Before and during the first roster load the header shows no name, then the window title. */
    @Test
    fun firstRosterLoadShowsNoPlaceholderNameUntilTheTitleArrives() {
        val controller = render()

        composeRule.onNodeWithText(UNKNOWN).assertDoesNotExist()
        composeRule.runOnIdle { controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED) }
        composeRule.onNodeWithText(UNKNOWN).assertDoesNotExist()
        composeRule.runOnIdle { controller.window.install(MarmotWindowTestFakes.conversationFrame(PEER_NAME)) }
        composeRule.onNodeWithText(PEER_NAME).assertExists()
    }

    /** A failed first load reads "Unknown", and a later retry's loading state keeps it. */
    @Test
    fun settledRosterWithoutAPeerStillReadsUnknownThroughLaterRetries() {
        val controller = render()

        composeRule.runOnIdle {
            controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED)
            controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.FAILED)
        }
        composeRule.onNodeWithText(UNKNOWN).assertExists()
        composeRule.runOnIdle { controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED) }
        composeRule.onNodeWithText(UNKNOWN).assertExists()
    }

    /** A settled roster that names the peer before its profile or npub is cached keeps the header blank. */
    @Test
    fun knownPeerWithoutANameStaysBlankUntilTheTitleArrives() {
        val controller = render(roster = GroupMemberSnapshot(listOf(member(ACCOUNT_ID, local = true), member(PEER_ID))))

        settleRoster(controller)
        composeRule.onNodeWithText(UNKNOWN).assertDoesNotExist()
        composeRule.runOnIdle { controller.window.install(MarmotWindowTestFakes.conversationFrame(PEER_NAME)) }
        composeRule.onNodeWithText(PEER_NAME).assertExists()
    }

    /** A peer whose own display name is "Unknown" is shown by that name. */
    @Test
    fun peerActuallyNamedUnknownStillShowsThatName() {
        val roster = GroupMemberSnapshot(listOf(member(ACCOUNT_ID, local = true), member(PEER_ID)))
        val controller =
            render(roster) {
                it.profiles.seedPresentationForTest(PEER_ID, ProfilePresentation(UNKNOWN, avatarUrl = null))
            }

        settleRoster(controller)
        composeRule.onNodeWithText(UNKNOWN).assertExists()
    }

    /** Completes one roster load, so only the peer's name can keep the header blank. */
    private fun settleRoster(controller: ConversationController) =
        composeRule.runOnIdle {
            controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED)
            controller.memberRosterLoadTracker.transition(GroupRosterRefreshEvent.SUCCEEDED)
        }

    /** Renders the real top bar for an unnamed conversation, with [roster] as its cached member snapshot. */
    private fun render(
        roster: GroupMemberSnapshot? = null,
        seed: (WhiteNoiseAppState) -> Unit = {},
    ): ConversationController {
        val appState = topBarTestAppState(context, ACCOUNT_REF, ACCOUNT_ID).also(seed)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = topBarTestGroup(GROUP_ID, ACCOUNT_ID).copy(name = ""),
                initialMemberSnapshot = roster,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    TopBarUnderTest(appState, controller, openDetailsDescription = "Details")
                }
            }
        }
        return controller
    }

    /** One roster entry; [local] marks the viewing account's own membership. */
    private fun member(
        accountIdHex: String,
        local: Boolean = false,
    ) = AppGroupMemberRecordFfi(memberIdHex = accountIdHex, account = if (local) accountIdHex else null, local = local)

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        val PEER_ID = "02" + "00".repeat(31)
        const val PEER_NAME = "Alex"
        const val UNKNOWN = "Unknown"
    }
}
