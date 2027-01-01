package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.publishNpubPresentation
import dev.ipf.whitenoise.android.state.quickAccountSwitching
import dev.ipf.whitenoise.android.state.updateQuickAccountSwitching
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.account.otherAccountAvatarTag
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Drives the actual chat-list actions while MarmotKit is still reading an off-window saved conversation. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w660dp-h800dp-mdpi")
class PendingChatShellTest {
    private val effectJobs = MainLooperEffectJobs()

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>(effectContext = effectJobs)
    private val shell = MountedContractShell(rule)

    private val held = HeldRouteReads(effectJobs, TimeUnit.SECONDS.toMillis(60))
    private lateinit var current: MainShellStateHolder

    /** With the same delayed response and no list action, the successor must actually open. */
    @Test fun uninterruptedLookupOpensTheChat() =
        withPendingRead(false) { fixture, _ ->
            held.release.countDown()
            shell.awaitCondition { current.selectedChat.value?.id == fixture.target.groupIdHex }
        }

    /** The single-pane list must retain the selected row after the old lookup has completely finished. */
    @Test fun selectingAnotherRowKeepsSelection() =
        withPendingRead(false) { fixture, saved ->
            val row = rule.onNodeWithTag("chat.row.${fixture.rows[1].groupIdHex}")
            row.performSemanticsAction(SemanticsActions.OnLongClick) { it() }
            shell.settle()
            rule.onNodeWithTag("chat.action.Select").performClick()
            shell.settle()
            row.assertIsSelected()
            finishRead()
            row.assertIsDisplayed().assertIsSelected()
            rule.onNodeWithTag("chats.selection.close").assertIsDisplayed()
            assertNull(saved.get<String>(GROUP_KEY))
        }

    /** Keep unsaved changes to an existing folder while the assignment sheet is still open. */
    @Test fun folderPickerKeepsUnappliedSelection() =
        duringRestore { fixture, finish ->
            val folders = fixture.appState.chatFolderPreferences
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            val folder = rule.runOnIdle { checkNotNull(folders.createFolder(owner, "Work")) }
            shell.settle()
            val row = rule.onNodeWithTag("chat.row.${fixture.rows[1].groupIdHex}")
            row.performSemanticsAction(SemanticsActions.OnLongClick) { it() }
            shell.settle()
            rule.onNodeWithText("Add to folder").performClick()
            shell.settle()
            val choice = rule.onNodeWithTag("chat.folderChoice.${folder.id}")
            choice.performClick().assertIsOn()
            finish()
            choice.assertIsDisplayed().assertIsOn()
            assertTrue(folders.membershipFor(owner, folder.id).isEmpty())
        }

    /** A new folder has no saved name until Save. A late chat cannot dispose this draft. */
    @Test fun newFolderKeepsItsDraft() =
        duringRestore { fixture, finish ->
            val row = rule.onNodeWithTag("chat.row.${fixture.rows[1].groupIdHex}")
            row.performSemanticsAction(SemanticsActions.OnLongClick) { it() }
            shell.settle()
            rule.onNodeWithText("Add to folder").performClick()
            shell.settle()
            rule.onNodeWithText("New folder").performClick()
            shell.settle()
            rule.onNodeWithTag("folder.name").performTextReplacement("Keep this draft")
            finish()
            rule.onNodeWithText("Keep this draft").assertIsDisplayed()
        }

    /** Use the DM row's accessible Open profile action, which goes through MainShell's profile callback. */
    @Test fun dmProfileDoesNotRevealTheSavedChat() =
        duringRestore { fixture, finish ->
            val row = rule.onNodeWithTag("chat.row.${fixture.rows.first().groupIdHex}")
            val actions = row.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            rule.runOnIdle { assertTrue(actions.single { it.label == "Open profile" }.action()) }
            shell.awaitCondition { fixture.appState.pendingProfileNpub != null }
            finish()
            assertEquals(PROFILE, fixture.appState.pendingProfileNpub)
            rule.runOnIdle { fixture.appState.clearPresentedProfile() }
            shell.settle()
            assertNull(current.selectedChat.value)
        }

    /** The real picker hands off to Add Identity without opening another chat on the way out. */
    @Test fun addIdentityRetiresSavedChat() =
        duringRestore { _, finish ->
            rule.onNodeWithTag("chats.switchProfile").performClick()
            shell.settle()
            rule.onNodeWithTag("profile_switcher.add_profile").performClick()
            shell.settle()
            rule.onNodeWithTag("onboarding.welcome.sign_in").assertExists()
            finish()
        }

    /** A profile tap must claim its own request before activation, even after the selector is showing. */
    @Test fun profileSelectionClaimsItsOwnTap() =
        duringRestore { _, finish ->
            rule.onNodeWithTag("chats.switchProfile").performClick()
            shell.settle()
            val before = current.listInput.revision
            rule.onNodeWithTag("profile_switcher.profile.$NEXT").performClick()
            assertTrue(current.listInput.revision > before)
            finish()
        }

    /** The quick avatar bypasses the full picker and starts a switch through the shell. */
    @Test fun quickSwitchRetiresSavedChat() =
        duringRestore(quick = true) { _, finish ->
            rule.onNodeWithTag(otherAccountAvatarTag(NEXT), useUnmergedTree = true).performTouchInput { click() }
            finish()
        }

    /** Tapping the playback strip claims the list even when its source cannot be loaded. */
    @Test fun playbackSourceRetiresSavedChat() {
        try {
            duringRestore { _, finish ->
                rule.runOnIdle { startVoiceSession() }
                shell.settle()
                rule.onNodeWithText("Maya").performClick()
                finish()
            }
        } finally {
            VoicePlaybackController.stop()
        }
    }

    /** The saved predecessor is not in the window. Its exact read would return the current chat. */
    private fun duringRestore(
        quick: Boolean = false,
        exercise: (ReturnFixture, finish: () -> Unit) -> Unit,
    ) = withPendingRead(quick) { fixture, saved ->
        val before = current.listInput.revision
        exercise(fixture) {
            rule.runOnIdle {
                assertTrue("the list action must retire the old lookup", current.listInput.revision > before)
                assertNull(saved.get<String>(GROUP_KEY))
            }
            finishRead()
        }
    }

    /** Wait through the stale continuation, including a cancelled lookup's IO child. */
    private fun finishRead() {
        held.release.countDown()
        shell.awaitCondition { held.completed() }
        shell.settle()
        assertNull(current.selectedChat.value)
    }

    /** Mount the production shell and hold the saved row until the test releases it. */
    private fun withPendingRead(
        quick: Boolean,
        exercise: (ReturnFixture, SavedStateHandle) -> Unit,
    ) {
        val saved = SavedStateHandle(mapOf(ACCOUNT_KEY to ConversationTimelineTestIds.ACCOUNT_REF, GROUP_KEY to OLD))
        val fixture = fixture()
        fixture.appState.profiles.publishNpubPresentation(ConversationTimelineTestIds.SENDER_ID, PROFILE)
        val original = fixture.appState.quickAccountSwitching
        fixture.appState.updateQuickAccountSwitching(quick)
        try {
            shell.withMountedShell(
                mutableStateOf(660.dp),
                fixture,
                { MainShell(appState = fixture.appState, stateHolder = it) },
                saved,
            ) { _, holder ->
                current = holder
                shell.awaitCondition { held.started.count == 0L }
                assertEquals(OLD, saved.get<String>(GROUP_KEY))
                exercise(fixture, saved)
            }
        } finally {
            held.release.countDown()
            fixture.appState.updateQuickAccountSwitching(original)
        }
    }

    /** The initial window lacks the predecessor. Only the held read reveals its current row. */
    private fun fixture() =
        ReturnFixture(
            additionalAccounts = listOf(UiOtherFixtures.account(NEXT, "83".repeat(32))),
            distinctGroupsPerRow = true,
            exactSuccessorId = ConversationTimelineTestIds.GROUP_ID,
            customizeRow = { index, row ->
                if (index == 0) {
                    row.copy(
                        groupName = "",
                        conversationKind = ChatConversationKindFfi.DIRECT,
                        avatarUrl = "https://example.invalid/avatar",
                    )
                } else {
                    row
                }
            },
            beforeChatListRow = { id ->
                if (id == OLD) held.awaitRelease()
            },
        )

    /** Publish a real transport control with no media playback or platform codec. */
    @Suppress("UNCHECKED_CAST")
    private fun startVoiceSession() {
        val field = VoicePlaybackController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        val state = field.get(VoicePlaybackController) as MutableStateFlow<VoicePlaybackController.PlaybackState>
        val source = VoicePlaybackSource(ConversationTimelineTestIds.ACCOUNT_REF, "group", "message", "Maya")
        state.value =
            VoicePlaybackController.PlaybackState(key = "voice", ready = true, sessionId = 10, source = source)
    }

    private companion object {
        const val ACCOUNT_KEY = "main_shell_selected_account_ref"
        const val GROUP_KEY = "main_shell_selected_group_id"
        const val NEXT = "next"
        val OLD = "de".repeat(16)
        val PROFILE = "npub1" + "a".repeat(58)
    }
}
