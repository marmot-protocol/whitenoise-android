package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real picker callbacks exercise local pending intent, persisted state and same-frame callback ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatOrganizationOwnerTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var app: WhiteNoiseAppState
    private var dismissed = 0

    /** Prepares the shared fixture before each test. */
    @Before fun setup() {
        context
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        app = chatOrganizationAppState(context)
    }

    /** Selecting mixed folder does not write until save. */
    @Test fun selectingMixedFolderDoesNotWriteUntilSave() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        app.chatFolderPreferences.setChatInFolder("alice", folder.id, "g1", true)
        show()
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").performClick().assertIsOn()
        assertEquals(setOf("g1"), app.chatFolderPreferences.membershipFor("alice", folder.id))
        composeRule.onNodeWithTag("chat.folderSave").performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("g1", "g2"), app.chatFolderPreferences.membershipFor("alice", folder.id))
        assertEquals(1, dismissed)
    }

    /** Done with nothing changed closes the sheet and leaves every membership as it was. */
    @Test fun doneWithoutChangesClosesWithoutWriting() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        app.chatFolderPreferences.setChatInFolder("alice", folder.id, "g1", true)
        show()
        composeRule.onNodeWithTag("chat.folderSave").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("g1"), app.chatFolderPreferences.membershipFor("alice", folder.id))
        assertEquals(1, dismissed)
    }

    /** Actual saved state restoration keeps pending intent without writing. */
    @Test fun actualSavedStateRestorationKeepsPendingIntentWithoutWriting() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            WhiteNoiseTheme { ChatFolderPickerSheet(app, listOf("g1", "g2"), {}, { dismissed++ }) }
        }
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").assertIsOn()
        assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
        composeRule.onNodeWithTag("chat.folderSave").performClick()
        assertEquals(setOf("g1", "g2"), app.chatFolderPreferences.membershipFor("alice", folder.id))
    }

    /** A save captured before the sheet's close button in the same frame does not write. */
    @Test fun capturedSaveAfterCloseInSameFrameDoesNotWrite() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        show()
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").performClick()
        val save = click("chat.folderSave")
        val close =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.close))
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            close()
            save()
            assertEquals(0, dismissed)
            assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
        assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
    }

    /**
     * Done, New folder and folder toggles are ignored while a dismiss drag heads for Hidden;
     * once the drag turns back, toggles and Done work again.
     */
    @Test fun reversedDismissDragKeepsDoneSaving() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        show()
        val row = composeRule.onNodeWithTag("chat.folderChoice.${folder.id}")
        val toggle = click("chat.folderChoice.${folder.id}")
        val save = click("chat.folderSave")
        val create = click("chat.folderCreate")
        row.performTouchInput {
            down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, DRAG_STEP_PX)) }
            advanceEventTime(DRAG_PAUSE_MILLIS)
        }
        composeRule.runOnIdle {
            toggle()
            save()
            create()
            assertEquals(0, dismissed)
            assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
        }
        row.performTouchInput {
            repeat(DRAG_STEPS) { moveBy(Offset(0f, -DRAG_STEP_PX)) }
            advanceEventTime(DRAG_PAUSE_MILLIS)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissed)
        // The ignored mid-drag toggle left the folder unchecked, so this click checks it.
        row.performClick()
        composeRule.onNodeWithTag("chat.folderSave").performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("g1", "g2"), app.chatFolderPreferences.membershipFor("alice", folder.id))
        assertEquals(1, dismissed)
    }

    /** Captured save after account switch cannot write either account. */
    @Test fun capturedSaveAfterAccountSwitchCannotWriteEitherAccount() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        show()
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").performClick()
        val save = click("chat.folderSave")
        composeRule.runOnIdle {
            replaceChatOrganizationAccount(app, "bob")
            save()
        }
        assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
        assertTrue(app.chatFolderPreferences.membershipFor("bob", folder.id).isEmpty())
    }

    /** Native new folder handoff cancels uncommitted picker choices. */
    @Test fun nativeNewFolderHandoffCancelsUncommittedPickerChoices() {
        val folder = app.chatFolderPreferences.createFolder("alice", "Work")!!
        var creates = 0
        composeRule.setContent {
            WhiteNoiseTheme { ChatFolderPickerSheet(app, listOf("g1", "g2"), { creates++ }, {}) }
        }
        composeRule.onNodeWithTag("chat.folderChoice.${folder.id}").performClick()
        val save = click("chat.folderSave")
        composeRule.onNodeWithTag("chat.folderCreate").performClick()
        composeRule.runOnIdle { save() }
        assertEquals(1, creates)
        assertTrue(app.chatFolderPreferences.membershipFor("alice", folder.id).isEmpty())
    }

    /** Shows the surface under test. */
    private fun show() {
        composeRule.setContent {
            WhiteNoiseTheme { ChatFolderPickerSheet(app, listOf("g1", "g2"), {}, { dismissed++ }) }
        }
    }

    /** Clicks the node with the given tag. */
    private fun click(tag: String) =
        composeRule
            .onNodeWithTag(tag)
            .fetchSemanticsNode()
            .config[SemanticsActions.OnClick]
            .action!!
}

private const val DRAG_STEPS = 10
private const val DRAG_STEP_PX = 40f
private const val DRAG_PAUSE_MILLIS = 200L

/** Local account metadata fixture; no native identity, publication or user data is created. */
internal fun chatOrganizationAppState(context: Context): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        accounts =
            listOf(
                AccountSummaryFfi(
                    label = "alice",
                    accountIdHex = "a".repeat(64),
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                ),
            ),
        activeAccountRef = "alice",
    )

/**
 * Mirrors the actual Compose-observable account replacement without invoking unrelated native account setup
 * in UI tests.
 */
internal fun replaceChatOrganizationAccount(
    app: WhiteNoiseAppState,
    account: String,
) {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setActiveAccountRef", String::class.java)
        .apply { isAccessible = true }
        .invoke(app, account)
}
