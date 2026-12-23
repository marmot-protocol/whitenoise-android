package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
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

/** A group save that ends after its screen was recreated closes the edit it saved and no other (#5975). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1200dp-mdpi")
class GroupEditLateSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val saved = CompletableDeferred<Unit>()

    /** An editor opened after Back stays open when the earlier save ends, and takes text again. */
    @Test fun aLateSaveKeepsAnEditorOpenedAfterIt() {
        val controller = saveNameAndRecreate()
        val editor = GroupEditorOpenState(controller)
        Espresso.pressBack()
        composeRule.waitForIdle()
        assertNull(controller.unsavedEdits.group)
        composeRule.runOnIdle { editor.value = true }
        val reopened = checkNotNull(controller.unsavedEdits.group)

        finishSave(controller)

        assertSame(reopened, controller.unsavedEdits.group)
        val label = context.getString(R.string.description)
        composeRule.onNode(hasSetTextAction() and hasText(label)).performTextInput(DESCRIPTION)
        assertEquals(DESCRIPTION, reopened.description.text.toString())
    }

    /** The editor that came back with the saved edit still closes once the save succeeds. */
    @Test fun aLateSaveClosesItsOwnRestoredEditor() {
        val controller = saveNameAndRecreate()

        finishSave(controller)

        assertNull(controller.unsavedEdits.group)
        composeRule.onNodeWithText(NEW_NAME).assertDoesNotExist()
    }

    /** Opens the editor, starts saving a new name and recreates the screen while the save is pending. */
    private fun saveNameAndRecreate(): ConversationController {
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
                accountIdHexResolver = { ACCOUNT_ID },
            )
        val controller = controller(appState)
        val screen = StateRestorationTester(composeRule)
        GroupEditorOpenState(controller).value = true
        screen.setContent {
            val editor = remember(controller) { GroupEditorOpenState(controller) }
            WhiteNoiseTheme {
                if (editor.value) GroupEditScreen(appState, controller, onBack = { editor.value = false })
            }
        }
        composeRule.onNode(hasSetTextAction() and hasText(OLD_NAME)).performTextReplacement(NEW_NAME)
        composeRule.onNodeWithText(context.getString(R.string.save_group)).performClick()
        composeRule.runOnIdle { assertEquals("the save is pending", OLD_NAME, controller.group.name) }
        screen.emulateSavedInstanceStateRestore()
        // The fields take no input while the save is pending, so the restored one is found by its text alone.
        composeRule.onNodeWithText(NEW_NAME).assertExists()
        return controller
    }

    /** Lets the native save succeed and waits until the group carries the new name. */
    private fun finishSave(controller: ConversationController) {
        saved.complete(Unit)
        composeRule.waitUntil(5_000) { controller.group.name == NEW_NAME && !controller.mutationInFlight }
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
