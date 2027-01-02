package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSecureStore
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FolderCommitRecordingPreferences
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val A = "folder-account-a"
private const val B = "folder-account-b"
private const val UNREAD = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID

/** Shared real folder store and two accounts for editor and navigation tests. */
internal abstract class ChatFolderStoreFixture {
    @get:Rule val composeRule = createComposeRule()
    protected val app = ApplicationProvider.getApplicationContext<Context>()

    /** Isolate only the host-test folder preference store. */
    @Before fun clearFolders() {
        app
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Installs a folder store whose next preference write can be made to fail. */
    protected fun failingFolderPreferences(
        state: WhiteNoiseAppState,
        asyncOnMain: Boolean = false,
    ): FolderCommitRecordingPreferences {
        val preferences =
            FolderCommitRecordingPreferences(
                app.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
        val store = ChatFolderPreferences(app, preferences, asyncOnMain = asyncOnMain)
        store.foldersFor(A)
        state.javaClass
            .getDeclaredField("chatFolderPreferences")
            .apply { isAccessible = true }
            .set(state, store)
        return preferences
    }

    /** Existing native AppState and preference store with two user-owned synthetic test identities. */
    protected fun appState() = UiOtherFixtures.appState(app, A, accounts = listOf(account(A, "a"), account(B, "b")))

    /** Builds an account fixture. */
    private fun account(
        ref: String,
        hex: String,
    ) = UiOtherFixtures.account(ref, hex.repeat(64))
}

/** Real per-account folder persistence and UI ownership; no protocol cache or synthetic save callback replaces it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1400dp-mdpi")
internal class ChatFolderOwnershipTest : ChatFolderStoreFixture() {
    /** An existing folder's visibility edit saves without Save and stays saved across rotation. */
    @Test fun emptyVisibilityEditAutosavesAndSurvivesRotation() {
        val state = appState()
        val store = state.chatFolderPreferences
        val folder = store.createFolder(A, "Empty")!!
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { WhiteNoiseTheme { ChatFolderEditScreen(state, A, folder.id, {}) } }
        composeRule.onNodeWithTag("folder.save").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.showWhenEmpty").performClick()
        composeRule.waitForIdle()
        assertTrue(store.foldersFor(A).first { it.id == folder.id }.showWhenEmpty)
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        assertTrue(store.foldersFor(A).first { it.id == folder.id }.showWhenEmpty)
        assertTrue(ChatFolderPreferences(app).foldersFor(A).first { it.id == folder.id }.showWhenEmpty)
    }

    /** A renamed default renders the stored name in the row and the actual editor prefill. */
    @Test fun renamedDefaultIsVisibleInListAndEditor() {
        val state = appState()
        val store = state.chatFolderPreferences
        store.foldersFor(A)
        store.renameFolder(A, UNREAD, "Catch up")
        showList(state)
        composeRule.onNodeWithText("Catch up").performClick()
        composeRule.onNodeWithTag("folder.name").assertExists()
        composeRule.onNodeWithText("Catch up").assertExists()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals("Catch up", store.foldersFor(A).first { it.id == UNREAD }.name)
    }

    /** An account switch discards a delete confirmation, including its captured same-frame callback. */
    @Test fun staleDeleteCannotRemoveEitherAccountsDefault() {
        val state = appState()
        state.chatFolderPreferences.foldersFor(A)
        state.chatFolderPreferences.foldersFor(B)
        showList(state)
        composeRule
            .onNodeWithContentDescription(
                app.getString(R.string.actions_for, app.getString(R.string.chat_list_filter_unread)),
            ).performClick()
        composeRule.onNodeWithText(app.getString(R.string.delete)).performClick()
        val confirm =
            composeRule
                .onNodeWithTag("folder.delete_confirm")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            state.replaceActiveAccountForTest(B)
            confirm()
        }
        composeRule.onNodeWithTag("folder.delete_dialog").assertDoesNotExist()
        assertTrue(state.chatFolderPreferences.foldersFor(A).any { it.id == UNREAD })
        assertTrue(state.chatFolderPreferences.foldersFor(B).any { it.id == UNREAD })
    }

    /** The editor's captured confirmation cannot delete after the account changes. */
    @Test fun staleEditorDeleteCannotRemoveEitherAccountsFolder() {
        val state = appState()
        state.chatFolderPreferences.foldersFor(A)
        state.chatFolderPreferences.foldersFor(B)
        showEditor(state, UNREAD)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.delete"))
        composeRule.onNodeWithTag("folder.delete").performClick()
        val confirm =
            composeRule
                .onNodeWithTag("folder.delete_confirm")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            state.replaceActiveAccountForTest(B)
            confirm()
        }
        composeRule.onNodeWithTag("folder.delete_dialog").assertDoesNotExist()
        assertTrue(state.chatFolderPreferences.foldersFor(A).any { it.id == UNREAD })
        assertTrue(state.chatFolderPreferences.foldersFor(B).any { it.id == UNREAD })
    }

    /** Editor composition and unsaved fields are removed when the folder-list account changes. */
    @Test fun accountSwitchClosesOldDraftBeforeCreatingNewFolder() {
        val state = appState()
        showList(state)
        composeRule.onNodeWithContentDescription(app.getString(R.string.folder_new_title)).performClick()
        composeRule.onNodeWithTag("folder.name").performTextReplacement("A draft")
        composeRule.runOnIdle { state.replaceActiveAccountForTest(B) }
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(app.getString(R.string.folder_new_title)).performClick()
        composeRule.onNodeWithTag("folder.save").assertIsNotEnabled()
        composeRule.onNodeWithText("A draft").assertDoesNotExist()
        assertFalse(state.chatFolderPreferences.foldersFor(B).any { it.name == "A draft" })
    }

    /** Save checks the current account inside the callback, before a recomposition can hide the old editor. */
    @Test fun sameFrameSaveAfterAccountSwitchIsIgnored() {
        val state = appState()
        showEditor(state)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Old account draft")
        val save = saveAction()
        composeRule.runOnIdle {
            state.replaceActiveAccountForTest(B)
            save()
        }
        assertFalse(state.chatFolderPreferences.foldersFor(A).any { it.systemKind == null })
        assertFalse(state.chatFolderPreferences.foldersFor(B).any { it.systemKind == null })
    }

    /** Duplicate activation before the caller removes this editor creates only one persisted folder. */
    @Test fun duplicateSaveCreatesOneFolder() {
        val state = appState()
        var closed = 0
        showEditor(state, onClose = { closed++ })
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Work")
        val save = saveAction()
        composeRule.runOnIdle {
            save()
            save()
        }
        assertEquals(1, closed)
        assertEquals(1, state.chatFolderPreferences.foldersFor(A).count { it.name == "Work" })
    }

    /** A folder removed elsewhere is reported, keeps the draft on screen and is never recreated by autosave. */
    @Test fun deletionDuringEditingKeepsDraftWithoutRecreatingFolder() {
        val state = appState()
        val folder = state.chatFolderPreferences.createFolder(A, "Work")!!
        var closed = false
        showEditor(state, folder.id) { closed = true }
        composeRule.onNodeWithTag("folder.addDescription").performClick()
        composeRule.runOnIdle { state.chatFolderPreferences.deleteFolder(A, folder.id) }
        composeRule.onNodeWithTag("folder.description").performTextReplacement("Keep this draft")
        composeRule.onNodeWithText(app.getString(R.string.folder_unavailable)).assertExists()
        composeRule.onNodeWithText("Keep this draft").assertExists()
        assertFalse(closed)
        assertFalse(state.chatFolderPreferences.foldersFor(A).any { it.id == folder.id })
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertTrue(closed)
        assertFalse(ChatFolderPreferences(app).foldersFor(A).any { it.id == folder.id })
    }

    /** Autosaved edits belong to the account and folder that opened the editor, even across an account switch. */
    @Test fun autosaveStaysWithOriginatingAccountAndFolder() {
        val state = appState()
        val store = state.chatFolderPreferences
        store.foldersFor(A)
        store.foldersFor(B)
        showEditor(state, UNREAD)
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Mine")
        composeRule.runOnIdle { state.replaceActiveAccountForTest(B) }
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).assertDoesNotExist()
        val reloaded = ChatFolderPreferences(app)
        assertEquals("Mine", reloaded.foldersFor(A).first { it.id == UNREAD }.name)
        assertEquals("", reloaded.foldersFor(B).first { it.id == UNREAD }.name)
        assertEquals(1, reloaded.foldersFor(A).count { it.name == "Mine" })
    }

    /** A failed autosave is shown; the first Back stays to show it and retries, so the edit is not lost. */
    @Test fun autosaveFailureIsShownAndBackRetries() {
        val state = appState()
        val preferences = failingFolderPreferences(state)
        val store = state.chatFolderPreferences
        var closed = 0
        showEditor(state, UNREAD, onClose = { closed++ })
        composeRule.runOnIdle { preferences.failNext = true }
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Retry rename")
        composeRule.onNodeWithText(app.getString(R.string.folder_autosave_failed)).assertExists()
        assertEquals("", store.foldersFor(A).first { it.id == UNREAD }.name)
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals(1, closed)
        assertEquals("Retry rename", ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name)
    }

    /** A Back whose retry also fails keeps the editor open with the draft; only a second Back leaves. */
    @Test fun failedBackRetryKeepsEditorOpenOnce() {
        val state = appState()
        val preferences = failingFolderPreferences(state)
        var closed = 0
        showEditor(state, UNREAD, onClose = { closed++ })
        composeRule.runOnIdle { preferences.failNext = true }
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Kept rename")
        composeRule.runOnIdle { preferences.failNext = true }
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals(0, closed)
        composeRule.onNodeWithText("Kept rename").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.folder_autosave_failed)).assertExists()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals(1, closed)
    }

    /** An edit the store rejected is still unsaved after a configuration change, so leaving retries it. */
    @Test fun rejectedEditIsRetriedAfterRecreation() {
        val state = appState()
        val preferences = failingFolderPreferences(state)
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { WhiteNoiseTheme { ChatFolderEditScreen(state, A, UNREAD, {}) } }
        composeRule.runOnIdle { preferences.failNext = true }
        composeRule.onNodeWithTag("folder.showWhenEmpty").performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_autosave_failed)).assertExists()
        // The outgoing composition's exit save fails too, so only the recreated editor can persist the edit.
        composeRule.runOnIdle { preferences.failNext = true }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        assertTrue(ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.showWhenEmpty)
    }

    /** A failed real preference transaction keeps the draft and re-enables Save for an explicit retry. */
    @Test fun atomicSaveFailureRetainsDraftForRetry() {
        val state = appState()
        val preferences =
            FolderCommitRecordingPreferences(
                app.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
        val store = ChatFolderPreferences(app, preferences)
        store.foldersFor(A)
        state.javaClass
            .getDeclaredField("chatFolderPreferences")
            .apply { isAccessible = true }
            .set(state, store)
        var closed = 0
        showEditor(state, onClose = { closed++ })
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Retry this draft")
        composeRule.runOnIdle { preferences.failNext = true }
        composeRule.onNodeWithTag("folder.save").performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_save_failed)).assertExists()
        composeRule.onNodeWithText("Retry this draft").assertExists()
        assertEquals(0, closed)
        assertFalse(store.foldersFor(A).any { it.name == "Retry this draft" })
        composeRule.onNodeWithTag("folder.save").performClick()
        assertEquals(1, closed)
        assertEquals(1, store.foldersFor(A).count { it.name == "Retry this draft" })
    }

    /** Move up persists existing IDs/order without losing the folder's membership, rule or description. */
    @Test fun menuReorderPersistsExactFolderDefinitionAcrossReload() {
        val state = appState()
        val store = state.chatFolderPreferences
        val folder = store.createFolder(A, "Work", "Team chats")!!
        store.setChatInFolder(A, folder.id, "g1", true)
        val rule = ChatFolderRule(keyword = "team", includeMuted = true)
        store.setFolderRule(A, folder.id, rule)
        val before = store.foldersFor(A).map { it.id }
        showList(state)
        composeRule.onNodeWithContentDescription(app.getString(R.string.actions_for, "Work")).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_move_up)).performClick()
        composeRule.waitForIdle()
        val reloaded = ChatFolderPreferences(app)
        val after = reloaded.foldersFor(A)
        val expected = before.toMutableList().apply { add(size - 2, removeAt(lastIndex)) }
        assertEquals(expected, after.map { it.id })
        assertEquals("Team chats", after.first { it.id == folder.id }.description)
        assertEquals(setOf("g1"), reloaded.membershipFor(A, folder.id))
        assertEquals(rule, reloaded.folderRule(A, folder.id))
    }

    /** Restore adds only missing defaults, retaining edited default and custom folder definitions. */
    @Test fun restorePreservesExistingDefaultAndCustomChanges() {
        val state = appState()
        val store = state.chatFolderPreferences
        val defaults = store.foldersFor(A)
        store.renameFolder(A, UNREAD, "Catch up")
        val rule = ChatFolderRule(unreadOnly = true, includeMuted = true)
        store.setFolderRule(A, UNREAD, rule)
        store.deleteFolder(A, defaults.first { it.systemKind == SystemFolderKind.ARCHIVED }.id)
        val custom = store.createFolder(A, "Work", "Keep me")!!
        showList(state)
        composeRule.onNodeWithText(app.getString(R.string.folder_restore_defaults)).performClick()
        assertEquals(SystemFolderKind.entries.toSet(), store.foldersFor(A).mapNotNull { it.systemKind }.toSet())
        assertEquals("Catch up", store.foldersFor(A).first { it.id == UNREAD }.name)
        assertEquals(rule, store.folderRule(A, UNREAD))
        assertEquals(custom, store.foldersFor(A).first { it.id == custom.id })
    }

    /** A real picker selection survives saved-state restoration, and only explicit Save persists it. */
    @Test fun unsavedMembershipSurvivesRotationAndSavesOnce() {
        val state = appState()
        val controller = ChatsController(state)
        state.attachChatsController(controller)
        controller.items = listOf(chatItem("g1"))
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { WhiteNoiseTheme { ChatFolderEditScreen(state, A, null, {}) } }
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Rotated")
        val inclusions = app.getString(R.string.smart_folder_always_include)
        composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasText(inclusions))
        composeRule.onNodeWithText(inclusions).performClick()
        composeRule.onNodeWithText(app.getString(R.string.folder_manual_hint)).assertExists()
        composeRule.onNode(hasTestTag("folder.choice.g1") and isToggleable()).performClick()
        composeRule.onNodeWithText(app.getString(R.string.done), substring = true).performClick()
        assertFalse(state.chatFolderPreferences.foldersFor(A).any { it.name == "Rotated" })
        restoration.emulateSavedInstanceStateRestore()
        composeRule
            .onNode(hasText(app.getString(R.string.smart_folder_always_include)) and hasText("1") and hasClickAction())
            .assertExists()
        composeRule.onNodeWithTag("folder.save").performClick()
        val folder = state.chatFolderPreferences.foldersFor(A).single { it.name == "Rotated" }
        assertEquals(setOf("g1"), state.chatFolderPreferences.membershipFor(A, folder.id))
    }

    /** Renders the real account-scoped list owner. */
    private fun showList(state: WhiteNoiseAppState) {
        composeRule.setContent { WhiteNoiseTheme { ChatFoldersScreen(state, {}) } }
    }

    /** Renders the real editor owner without removing it on a synthetic completion. */
    private fun showEditor(
        state: WhiteNoiseAppState,
        folder: String? = null,
        onClose: () -> Unit = {},
    ) {
        composeRule.setContent { WhiteNoiseTheme { ChatFolderEditScreen(state, A, folder, onClose) } }
    }

    /** Captured save cannot recreate private preferences during signout teardown. */
    @Test fun sameFrameSaveDuringSignOutDoesNotWrite() = teardownAction("Save", "SignOut")

    /** Captured save cannot recreate private preferences during wipe teardown. */
    @Test fun sameFrameSaveDuringWipeDoesNotWrite() = teardownAction("Save", "Wipe")

    /** Captured save cannot recreate private preferences during runtimereplacement teardown. */
    @Test fun sameFrameSaveDuringRuntimeReplacementDoesNotWrite() = teardownAction("Save", "RuntimeReplacement")

    /** Captured move cannot recreate private preferences during signout teardown. */
    @Test fun sameFrameMoveDuringSignOutDoesNotWrite() = teardownAction("Move", "SignOut")

    /** Captured move cannot recreate private preferences during wipe teardown. */
    @Test fun sameFrameMoveDuringWipeDoesNotWrite() = teardownAction("Move", "Wipe")

    /** Captured move cannot recreate private preferences during runtimereplacement teardown. */
    @Test fun sameFrameMoveDuringRuntimeReplacementDoesNotWrite() = teardownAction("Move", "RuntimeReplacement")

    /** Captured restore cannot recreate private preferences during signout teardown. */
    @Test fun sameFrameRestoreDuringSignOutDoesNotWrite() = teardownAction("Restore", "SignOut")

    /** Captured restore cannot recreate private preferences during wipe teardown. */
    @Test fun sameFrameRestoreDuringWipeDoesNotWrite() = teardownAction("Restore", "Wipe")

    /** Captured restore cannot recreate private preferences during runtimereplacement teardown. */
    @Test fun sameFrameRestoreDuringRuntimeReplacementDoesNotWrite() = teardownAction("Restore", "RuntimeReplacement")

    /** Captured delete cannot recreate private preferences during signout teardown. */
    @Test fun sameFrameDeleteDuringSignOutDoesNotWrite() = teardownAction("Delete", "SignOut")

    /** Captured delete cannot recreate private preferences during wipe teardown. */
    @Test fun sameFrameDeleteDuringWipeDoesNotWrite() = teardownAction("Delete", "Wipe")

    /** Captured delete cannot recreate private preferences during runtimereplacement teardown. */
    @Test fun sameFrameDeleteDuringRuntimeReplacementDoesNotWrite() = teardownAction("Delete", "RuntimeReplacement")

    /** Exercise real semantic callbacks after live teardown flags/generation and actual store cleanup. */
    @Suppress("LongMethod")
    private fun teardownAction(
        action: String,
        teardown: String,
    ) {
        val state = appState()
        val store = state.chatFolderPreferences
        val folder = store.foldersFor(A).first()
        if (action == "Restore") store.deleteFolder(A, folder.id)
        val visible = mutableStateOf(true)
        composeRule.setUiOtherContent {
            if (visible.value) {
                if (action == "Save") {
                    ChatFolderEditScreen(state, A, null, {})
                } else {
                    ChatFoldersScreen(state, {})
                }
            }
        }
        val callback =
            when (action) {
                "Save" -> {
                    composeRule.onNodeWithTag("folder.name").performTextReplacement("Teardown draft")
                    saveAction()
                }
                "Restore" ->
                    composeRule
                        .onNodeWithText(app.getString(R.string.folder_restore_defaults))
                        .fetchSemanticsNode()
                        .config[SemanticsActions.OnClick]
                        .action!!
                else -> {
                    composeRule
                        .onNodeWithContentDescription(
                            app.getString(R.string.actions_for, app.getString(R.string.chat_list_filter_unread)),
                        ).performClick()
                    if (action == "Move") {
                        composeRule
                            .onNodeWithText(app.getString(R.string.folder_move_down))
                            .fetchSemanticsNode()
                            .config[SemanticsActions.OnClick]
                            .action!!
                    } else {
                        composeRule.onNodeWithText(app.getString(R.string.delete)).performClick()
                        composeRule
                            .onNodeWithTag("folder.delete_confirm")
                            .fetchSemanticsNode()
                            .config[SemanticsActions.OnClick]
                            .action!!
                    }
                }
            }
        composeRule.runOnIdle {
            when (teardown) {
                "SignOut" -> state.signOutInProgress = true
                "Wipe" -> state.wipeInProgress = true
                else -> {
                    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
                    field.isAccessible = true
                    val generation = field.get(state) as MutableIntState
                    generation.intValue++
                }
            }
            store.clearAllForAccount(A)
            val disk =
                app
                    .getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .all
                    .toMap()
            callback()
            assertFalse(store.state.value.containsKey(A))
            assertEquals(
                disk,
                app
                    .getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .all,
            )
            visible.value = false
        }
    }

    /** Captures the installed semantic callback to test before recomposition disables/removes it. */
    private fun saveAction(): () -> Boolean =
        composeRule
            .onNodeWithTag("folder.save")
            .fetchSemanticsNode()
            .config[SemanticsActions.OnClick]
            .action!!

    private fun chatItem(groupIdHex: String): ChatListItem =
        ChatListItem(
            group = group(groupIdHex),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = null,
            projection =
                UiOtherFixtures.chatListRow(groupIdHex, "Group $groupIdHex").copy(updatedAt = 1uL),
        )

    /** Builds a group record fixture. */
    private fun group(id: String) =
        UiOtherFixtures.groupRecord(id, "nostr-$id").copy(
            endpoint = "endpoint-$id",
            encryptedMedia = encryptedMedia(),
        )

    /** Builds an encrypted media reference fixture. */
    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")
}

/** Relay navigation waits for durable folder edits, including retries across recreation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1400dp-mdpi")
internal class ChatFolderRelayRecoveryTest : ChatFolderStoreFixture() {
    /** A failed autosave during relay recovery keeps the existing folder and its error visible for retry. */
    @Test fun failedExistingFolderAutosaveBlocksFirstRelayRecoveryExit() {
        val state = appState()
        val preferences = failingFolderPreferences(state)
        val host = ShellPlaybackHost(state) {}
        var exits = 0
        val requestExit = {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    ChatFolderEditScreen(state, A, UNREAD, {})
                }
            }
        }
        composeRule.runOnIdle { preferences.failNext = true }
        val name = composeRule.onNodeWithTag("folder.name")
        name.performTextReplacement("Folder rename to keep")
        composeRule.runOnIdle {
            preferences.failNext = true
            requestExit()
            assertEquals(0, exits)
        }
        name.assertExists()
        composeRule.onNodeWithText("Folder rename to keep").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.folder_autosave_failed)).assertExists()
        composeRule.runOnIdle(requestExit)
        composeRule.waitUntil(5_000) { exits == 1 }
        assertEquals("Folder rename to keep", ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name)
    }

    /** An optimistic name survives reopening, but even the new editor must prove that the save succeeded. */
    @Test fun relayRecoveryWaitsForReopenedFolderDiskCommitAndAllowsRetry() = reopenedEditorRetry(useBack = false)

    /** Back must retry the failed disk acknowledgment even when local text matches the optimistic store. */
    @Test fun backCommitsReopenedFolderAfterRelayExitFails() = reopenedEditorRetry(useBack = true)

    /** An indefinitely failing disk cannot trap the user in the editor after the failed Relays shortcut. */
    @Test fun secondBackEscapesARepeatedFolderWriteFailure() = reopenedEditorRetry(useBack = true, recover = false)

    /** Fail both automatic and explicit writes across recreation and exercise each exit through the same editor. */
    private fun reopenedEditorRetry(
        useBack: Boolean,
        recover: Boolean = true,
    ) {
        val state = appState()
        val preferences = failingFolderPreferences(state, asyncOnMain = true)
        val visible = mutableStateOf(true)
        val host = ShellPlaybackHost(state) {}
        var exits = 0
        val requestExit = {
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ }
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    if (visible.value) ChatFolderEditScreen(state, A, UNREAD, { exits++ })
                }
            }
        }
        state.chatFolderPreferences.awaitPendingWrites()
        preferences.failNext = true
        preferences.failCommit = true
        composeRule.onNodeWithTag("folder.name").performTextReplacement("Folder rename to keep")
        composeRule.waitForIdle()
        state.chatFolderPreferences.awaitPendingWrites()
        val optimisticName =
            state.chatFolderPreferences
                .foldersFor(A)
                .first { it.id == UNREAD }
                .name
        assertEquals("Folder rename to keep", optimisticName)
        assertFalse(ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name == optimisticName)
        val error = app.getString(R.string.folder_autosave_failed)
        val initialCommitAttempts = preferences.commitAttempts.get()
        repeat(2) {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            composeRule.runOnIdle { visible.value = true }
            composeRule.onNodeWithText("Folder rename to keep").assertExists()
            composeRule.runOnIdle {
                requestExit()
                assertEquals(0, exits)
            }
            composeRule.waitUntil(5_000) { preferences.commitAttempts.get() == initialCommitAttempts + it + 1 }
            composeRule.waitUntil(5_000) { composeRule.onAllNodes(hasText(error)).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("Folder rename to keep").assertExists()
        }
        if (!recover) {
            assertSecondBackEscapes({ preferences.commitAttempts.get() - initialCommitAttempts }, { exits })
            return
        }
        preferences.failCommit = false
        if (useBack) {
            composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        } else {
            composeRule.runOnIdle(requestExit)
        }
        composeRule.waitUntil(5_000) { exits == 1 }
        assertEquals(initialCommitAttempts + 3, preferences.commitAttempts.get())
        assertEquals("Folder rename to keep", ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name)
    }

    /** After the two failed Relays requests each Back retries the save, but only the second Back leaves. */
    private fun assertSecondBackEscapes(
        attempts: () -> Int,
        exits: () -> Int,
    ) {
        val back = composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG)
        back.performClick()
        composeRule.waitUntil(5_000) { attempts() == 3 }
        composeRule.onNodeWithText(app.getString(R.string.folder_autosave_failed)).assertExists()
        composeRule.runOnIdle { assertEquals(0, exits()) }
        back.performClick()
        composeRule.waitUntil(5_000) { exits() == 1 }
        assertEquals(4, attempts())
    }

    /** Observe disk after each queued edit. The first acknowledgment must never jump to the last name. */
    @Test fun relayRecoveryNeverCommitsALaterOptimisticNameAheadOfQueuedEdits() {
        val state = appState()
        val preferences = failingFolderPreferences(state, asyncOnMain = true)
        val store = state.chatFolderPreferences
        val host = ShellPlaybackHost(state) {}
        var exits = 0
        val requestExit = { host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ } }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    ChatFolderEditScreen(state, A, UNREAD, {})
                }
            }
        }
        store.awaitPendingWrites()
        val initialCommitAttempts = preferences.commitAttempts.get()
        val queueHeld = CountDownLatch(1)
        val releaseQueue = CountDownLatch(1)
        val order = mutableListOf<String>()
        store.secureStore.enqueueWrite {
            queueHeld.countDown()
            check(releaseQueue.await(15, TimeUnit.SECONDS))
        }
        val name = composeRule.onNodeWithTag("folder.name")
        try {
            assertTrue("Folder write queue did not reach the barrier", queueHeld.await(5, TimeUnit.SECONDS))
            listOf("First", "Second", "Last").forEachIndexed { index, text ->
                name.performTextReplacement(text)
                composeRule.waitForIdle()
                assertEquals(text, store.foldersFor(A).first { it.id == UNREAD }.name)
                if (index == 0) {
                    composeRule.runOnIdle(requestExit)
                    composeRule.waitForIdle()
                }
                store.secureStore.enqueueRead {
                    order +=
                        ChatFolderPreferences(app)
                            .foldersFor(A)
                            .first { it.id == UNREAD }
                            .name
                            .orEmpty()
                }
            }
        } finally {
            releaseQueue.countDown()
        }
        store.awaitPendingWrites()
        assertEquals(listOf("First", "Second", "Last"), order)
        assertEquals(initialCommitAttempts, preferences.commitAttempts.get())
        composeRule.runOnIdle { assertEquals(0, exits) }
        composeRule.runOnIdle(requestExit)
        composeRule.waitUntil(5_000) { exits == 1 }
        assertEquals("Last", ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name)
    }

    /** Reverting to the same text while an older revision commits still requires a fresh confirmation. */
    @Test fun relayRecoveryRejectsAnIntermediateDraftCommitAfterTheRequestedNameReturns() {
        val state = appState()
        val preferences = failingFolderPreferences(state, asyncOnMain = true)
        val store = state.chatFolderPreferences
        val host = ShellPlaybackHost(state) {}
        var exits = 0
        val requestExit = { host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { exits++ } }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    ChatFolderEditScreen(state, A, UNREAD, {})
                }
            }
        }
        store.awaitPendingWrites()
        val initialCommitAttempts = preferences.commitAttempts.get()
        val committing = CountDownLatch(1)
        val completeCommit = CountDownLatch(1)
        preferences.beforeCommit = {
            committing.countDown()
            check(completeCommit.await(15, TimeUnit.SECONDS))
        }
        val name = composeRule.onNodeWithTag("folder.name")
        val requestedName = "Folder name to keep"
        val intermediateName = "Intermediate folder name"
        try {
            name.performTextReplacement(requestedName)
            composeRule.waitForIdle()
            assertEquals(requestedName, store.foldersFor(A).first { it.id == UNREAD }.name)
            composeRule.runOnIdle(requestExit)
            composeRule.waitForIdle()
            assertTrue("Exit did not reach the durable commit", committing.await(5, TimeUnit.SECONDS))
            name.performTextReplacement(intermediateName)
            composeRule.waitForIdle()
            assertEquals(intermediateName, store.foldersFor(A).first { it.id == UNREAD }.name)
            name.performTextReplacement(requestedName)
            composeRule.waitForIdle()
            assertEquals(requestedName, store.foldersFor(A).first { it.id == UNREAD }.name)
        } finally {
            preferences.beforeCommit = null
            completeCommit.countDown()
        }
        store.awaitPendingWrites()
        assertEquals(initialCommitAttempts + 1, preferences.commitAttempts.get())
        composeRule.runOnIdle { assertEquals("An intermediate commit must not open Relays", 0, exits) }
        composeRule.runOnIdle(requestExit)
        composeRule.waitUntil(5_000) { exits == 1 }
        assertEquals(initialCommitAttempts + 2, preferences.commitAttempts.get())
        assertEquals(requestedName, ChatFolderPreferences(app).foldersFor(A).first { it.id == UNREAD }.name)
    }
}
