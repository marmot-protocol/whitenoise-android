package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.AccountInventory
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupEditDraft
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forgetAccountLeftovers
import dev.ipf.whitenoise.android.state.pendingGroupEdit
import dev.ipf.whitenoise.android.state.pendingTitle
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Edit Group closes as soon as Save is tapped, and a save that fails gives the typed text back (#5937). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1200dp-mdpi")
class GroupEditLateSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val saved = CompletableDeferred<Unit>()
    private lateinit var appState: WhiteNoiseAppState

    /** With the native save held, the editor is closed and only the shown title is new. */
    @Test fun saveClosesTheEditorBeforeMdkAnswers() {
        val controller = saveName()

        assertNull(controller.unsavedEdits.group)
        assertEquals(NEW_NAME, controller.pendingTitle(GroupTitleCopy.Default))
        assertEquals("the group still has its confirmed name", OLD_NAME, controller.group.name)

        saved.complete(Unit)
        awaitSaveEnd(controller)
        assertNull(controller.pendingTitle(GroupTitleCopy.Default))
        assertEquals(NEW_NAME, controller.group.name)
    }

    /** After a failure the confirmed name is back, and the editor opens once with what was typed. */
    @Test fun aFailedSaveGivesTheTypedTextBackOnce() {
        val controller = saveName()
        saved.completeExceptionally(IllegalStateException("refused"))
        awaitSaveEnd(controller)
        assertNull(controller.pendingTitle(GroupTitleCopy.Default))
        assertEquals(OLD_NAME, controller.group.name)

        val editor = GroupEditorOpenState(controller)
        composeRule.runOnIdle { editor.value = true }
        composeRule.onNode(hasSetTextAction() and hasText(NEW_NAME)).assertExists()
        composeRule.runOnIdle { editor.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { editor.value = true }
        composeRule.onNode(hasSetTextAction() and hasText(OLD_NAME)).assertExists()
    }

    /** An editor opened while the save runs keeps its own text when that save ends. */
    @Test fun aLateFailureKeepsAnEditorOpenedMeanwhile() {
        val controller = saveName()
        composeRule.runOnIdle { GroupEditorOpenState(controller).value = true }
        val reopened = checkNotNull(controller.unsavedEdits.group)

        saved.completeExceptionally(IllegalStateException("refused"))
        awaitSaveEnd(controller)

        assertSame(reopened, controller.unsavedEdits.group)
        val label = context.getString(R.string.description)
        composeRule.onNode(hasSetTextAction() and hasText(label)).performTextInput(DESCRIPTION)
        assertEquals(DESCRIPTION, reopened.description.text.toString())
    }

    /** After sign-out, neither the shown name nor text kept from a failed save of that account remains. */
    @Test fun signingOutForgetsTheEdit() {
        val controller = saveName()
        appState.attachedChatList.pendingGroupEdits.keepUnsaved(ACCOUNT_ID, GROUP_ID, GroupEditDraft(controller.group))

        composeRule.runOnIdle { appState.forgetAccountLeftovers(ACCOUNT_ID.uppercase()) }

        assertNull(controller.pendingTitle(GroupTitleCopy.Default))
        assertNull(appState.attachedChatList.pendingGroupEdits.takeUnsaved(ACCOUNT_ID, GROUP_ID))
        saved.complete(Unit)
    }

    /** A save that fails after its account left this device brings no text back. */
    @Test fun aSaveThatFailsAfterSignOutKeepsNothing() {
        val controller = saveName()
        composeRule.runOnIdle { replaceAccounts(emptyList()) }
        saved.completeExceptionally(IllegalStateException("refused"))
        awaitSaveEnd(controller)
        assertNull(appState.attachedChatList.pendingGroupEdits.takeUnsaved(ACCOUNT_ID, GROUP_ID))
    }

    /** Nor does one whose account signed out but is still listed on this device. */
    @Test fun aSaveThatFailsForASignedOutAccountKeepsNothing() {
        val controller = saveName()
        composeRule.runOnIdle { replaceAccounts(appState.accounts.map { it.copy(signedOut = true) }) }
        saved.completeExceptionally(IllegalStateException("refused"))
        awaitSaveEnd(controller)
        assertNull(appState.attachedChatList.pendingGroupEdits.takeUnsaved(ACCOUNT_ID, GROUP_ID))
    }

    /** Text an earlier save left behind is dropped once a later save succeeds, so it can't undo that one. */
    @Test fun aLaterSaveDropsTheTextOfAnEarlierFailure() {
        val controller = saveName()
        appState.attachedChatList.pendingGroupEdits.keepUnsaved(ACCOUNT_ID, GROUP_ID, GroupEditDraft(controller.group))
        saved.complete(Unit)
        awaitSaveEnd(controller)
        assertNull(appState.attachedChatList.pendingGroupEdits.takeUnsaved(ACCOUNT_ID, GROUP_ID))
    }

    /** Sets the account list through the inventory that owns it, without native account teardown. */
    private fun replaceAccounts(accounts: List<AccountSummaryFfi>) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("accountInventory")
        field.isAccessible = true
        (field.get(appState) as AccountInventory).accounts = accounts
    }

    /** Opens the editor, types a new name and taps Save, while MDK does not answer. */
    private fun saveName(): ConversationController {
        appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
                accountIdHexResolver = { ACCOUNT_ID },
            )
        val controller = controller(appState)
        GroupEditorOpenState(controller).value = true
        composeRule.setContent {
            val editor = remember(controller) { GroupEditorOpenState(controller) }
            WhiteNoiseTheme {
                if (editor.value) GroupEditScreen(appState, controller, onBack = { editor.value = false })
            }
        }
        composeRule.onNode(hasSetTextAction() and hasText(OLD_NAME)).performTextReplacement(NEW_NAME)
        composeRule.onNodeWithText(context.getString(R.string.save_group)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(NEW_NAME).assertDoesNotExist()
        return controller
    }

    /** Waits until the save's result was applied. */
    private fun awaitSaveEnd(controller: ConversationController) {
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            controller.pendingGroupEdit == null && !controller.mutationInFlight
        }
        composeRule.waitForIdle()
    }

    /** A group without a description, administered by this account, whose save waits for [saved]. */
    private fun controller(appState: WhiteNoiseAppState) =
        ConversationController(
            appState = appState,
            initialGroup =
                UiOtherFixtures.groupRecord(GROUP_ID, "03".repeat(32)).copy(
                    profilePresent = true,
                    name = OLD_NAME,
                    description = "",
                    admins = listOf(ACCOUNT_ID),
                ),
            initialMemberSnapshot = GroupMemberSnapshot(listOf(AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true))),
            groupProfileUpdater = { _, _, _, _ -> saved.await() },
        )

    private companion object {
        const val ACCOUNT_REF = "personal"
        const val OLD_NAME = "Garden team"
        const val NEW_NAME = "Garden crew"
        const val DESCRIPTION = "Meets on Sundays"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
