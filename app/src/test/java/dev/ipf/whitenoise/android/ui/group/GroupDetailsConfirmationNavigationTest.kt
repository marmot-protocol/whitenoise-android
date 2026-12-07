package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.advanceLocalDeleteTestRuntime
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupDetailsConfirmationNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Management edit row and add description open the same editor. */
    @Test
    fun managementEditRowAndAddDescriptionOpenTheSameEditor() {
        render(detailsController(detailsGroup()))

        composeRule
            .onNodeWithText(context.getString(R.string.edit_group_info_title))
            .performScrollTo()
            .performClick()
        assertEditorIsOpen()

        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule
            .onNodeWithText(context.getString(R.string.add_group_description))
            .performScrollTo()
            .performClick()
        assertEditorIsOpen()
    }

    @Test
    fun nameIsReadOnlyWithoutCurrentAdminPermission() {
        val current = mutableStateOf(detailsController(detailsGroup(admin = false)))
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsScreen(
                    appState = current.value.appState,
                    controller = current.value.controller,
                    onBack = {},
                    onLeft = {},
                )
            }
        }

        listOf(
            detailsController(detailsGroup(groupId = "group-pending", pendingConfirmation = true)),
            detailsController(detailsGroup(groupId = "group-terminal", disbanded = true)),
        ).forEach { next ->
            composeRule.onNodeWithText(DETAILS_GROUP_NAME).assert(hasClickAction().not())
            composeRule.runOnIdle { current.value = next }
        }
        composeRule.onNodeWithText(DETAILS_GROUP_NAME).assert(hasClickAction().not())
    }

    @Test
    fun groupSwitchClosesEditorAndDoesNotCarryItsDraft() {
        val current = mutableStateOf(detailsController(detailsGroup()))
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsScreen(
                    appState = current.value.appState,
                    controller = current.value.controller,
                    onBack = {},
                    onLeft = {},
                )
            }
        }

        composeRule.onNode(hasText(DETAILS_GROUP_NAME) and hasClickAction()).performClick()
        assertEditorIsOpen()

        composeRule.runOnIdle {
            current.value = detailsController(detailsGroup(groupId = "group-b", name = "Second group"))
        }

        composeRule.onNode(hasText("Second group") and hasClickAction()).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.group_name)).assertDoesNotExist()
    }

    /** An old confirmation callback cannot act under a replacement runtime of the same account. */
    @Test
    fun retainedTransferConfirmationRejectsSameAccountRuntimeReplacement() {
        val mutations = java.util.concurrent.CopyOnWriteArrayList<String>()
        val nativeCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val fixture =
            detailsController(
                detailsGroup(),
                verifiedRoster = true,
                identity =
                    GroupDetailsIdentityFixture(
                        memberNames = mapOf("member-b" to "Bob", "member-c" to "Carol"),
                        marmotRuntime =
                            rejectingGroupAdminRuntime(
                                mutations,
                                nativeCalls,
                                java.util.concurrent.CopyOnWriteArrayList(),
                            ),
                    ),
            )
        render(fixture)
        composeRule.onNodeWithText(context.getString(R.string.leave_group)).performScrollTo().performClick()
        pickLeaveSuccessor(fixture.controller.memberDisplayName(fixture.controller.transferAdminCandidates().first()))
        val retained =
            composeRule
                .onNodeWithTag("confirmation.confirm")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        // The invitation-status loader keeps polling on its own schedule, so its reads can land at any point here.
        val background = setOf("npub", "subscribeEvents", "inviteDeliveries")
        val callsBefore = nativeCalls.filterNot { it in background }
        composeRule.runOnIdle {
            fixture.appState.advanceLocalDeleteTestRuntime()
            retained()
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), mutations)
        assertEquals(callsBefore, nativeCalls.filterNot { it in background })
    }

    /** Equal async Leave results replace the ticket without stranding the visible review. */
    @Test
    fun repeatedLeaveRequestKeepsEqualVisibleReviewUsable() {
        val mutations = java.util.concurrent.CopyOnWriteArrayList<String>()
        val nativeCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val promotions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val fixture =
            detailsController(
                detailsGroup(),
                verifiedRoster = true,
                membersOverride = listOf(detailsMember(DETAILS_SELF_HEX, local = true), detailsMember("member-b")),
                identity =
                    GroupDetailsIdentityFixture(
                        memberNames = mapOf("member-b" to "Bob"),
                        marmotRuntime = rejectingGroupAdminRuntime(mutations, nativeCalls, promotions),
                    ),
            )
        render(fixture)
        val leave = composeRule.onNodeWithText(context.getString(R.string.leave_group)).performScrollTo()
        val requestAgain = leave.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        leave.performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag("confirmation.confirm")).fetchSemanticsNodes().size == 1
        }
        val callsBefore = nativeCalls.size
        composeRule.runOnIdle { requestAgain() }
        composeRule.waitUntil(timeoutMillis = 5_000) { nativeCalls.size > callsBefore }
        composeRule.waitForIdle()
        // The node is still attached; verify its newly rendered action remains usable.
        assertEquals(emptyList<String>(), mutations)
        composeRule.onNodeWithTag("confirmation.confirm").assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { mutations.isNotEmpty() }
        composeRule.waitForIdle()
        assertEquals(listOf("promoteAdminDetailed"), mutations)
        assertEquals(listOf("member-b"), promotions)
    }

    private fun pickLeaveSuccessor(name: String) {
        val matcher = hasText(name) and hasClickAction()
        // Leave resolves the live roster on IO before opening the picker.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        composeRule.onNode(matcher).performClick()
    }

    private fun render(
        testController: GroupDetailsTestController,
        onOpenSearch: (() -> Unit)? = null,
        onStartGroupWithPeer: (RecipientSearch.Candidate) -> Unit = {},
        controllerState: androidx.compose.runtime.State<ConversationController>? = null,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsScreen(
                    appState = testController.appState,
                    controller = controllerState?.value ?: testController.controller,
                    onBack = {},
                    onLeft = {},
                    onOpenSearch = onOpenSearch,
                    onStartGroupWithPeer = onStartGroupWithPeer,
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Asserts editor is open. */
    private fun assertEditorIsOpen() {
        composeRule.onNodeWithText(context.getString(R.string.group_name)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.description)).assertIsDisplayed()
    }
}
