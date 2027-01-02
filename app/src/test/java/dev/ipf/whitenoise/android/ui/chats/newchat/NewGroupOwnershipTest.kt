package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.CreateGroupOptionsFfi
import dev.ipf.marmotkit.DetailedGroupCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.TestNip19
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChat
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual AppState and Material callbacks exercise ownership before recomposition hides obsolete controls. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupOwnershipTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Switching accounts cannot admit a captured selection action. */
    @Test fun accountSwitchRejectsCapturedSelection() = capturedSelection("account")

    /** Sign-out is live admission state rather than only a disabled visual. */
    @Test fun signOutRejectsCapturedSelection() = capturedSelection("signOut")

    /** Wipe invalidates selected-person actions in the same frame. */
    @Test fun wipeRejectsCapturedSelection() = capturedSelection("wipe")

    /** Replacing the native runtime invalidates otherwise identical account ownership. */
    @Test fun runtimeReplacementRejectsCapturedSelection() = capturedSelection("runtime")

    /** Continuing synchronously disposes picker intent before stale row callbacks can alter setup recipients. */
    @Test fun continueThenSameFrameSelectionCannotChangeMembers() = capturedSelection("continue")

    /** Back synchronously consumes old picker actions even before Compose removes the screen. */
    @Test fun backThenSameFrameSelectionCannotChangeMembers() = capturedSelection("back")

    /** Back from setup retains authored fields; member selection remains a temporary step. */
    @Test fun selectionSetupBackRetainsNameAndDescription() {
        val state = state()
        composeRule.setContent { WhiteNoiseTheme { NewGroupFlow(state, { _, _ -> }, {}) } }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Team 😀")
        composeRule.onNodeWithTag("group_setup.description").assertDoesNotExist()
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        composeRule.onNodeWithTag("group_setup.description").performTextReplacement("Plans for Friday")
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        composeRule.onNodeWithTag("group_setup.description").assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("new_group.continue").performClick()
        assertEquals("Team 😀", text("group_setup.name"))
        assertEquals("Plans for Friday", text("group_setup.description"))
    }

    /** Another account cannot inherit the first account's authored setup or selection. */
    @Test fun accountChangeDropsSetupDraft() {
        val state = state()
        composeRule.setContent { WhiteNoiseTheme { NewGroupFlow(state, { _, _ -> }, {}) } }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Private team")
        composeRule.runOnIdle { state.replaceActiveAccountForTest("second") }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        assertEquals("", text("group_setup.name"))
    }

    /** Unchecking a co-admin in Step 1 clears their Admin flag even if they are immediately re-added. */
    @Test fun stepOneUncheckPrunesInitialAdminAndReaddStartsOff() {
        val state = appStateWithDirectChat(GROUP_A, PEER_A)
        state.setContactNickname(PEER_A, "Ada")
        val ada = RecipientSearch.Candidate(PEER_A.uppercase(), "Ada", "npub1ada")
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupFlow(state, { _, _ -> }, {}, initialMembers = listOf(ada))
            }
        }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        val adminLabel = "${context.getString(R.string.admin)}, Ada"
        composeRule.onNodeWithContentDescription(adminLabel).assertIsOff().performClick()
        composeRule.onNodeWithContentDescription(adminLabel).assertIsOn()

        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("new_group.person.${PEER_A.uppercase()}").performClick()
        composeRule.onNodeWithTag("new_group.person.$PEER_A").performClick()
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithContentDescription(adminLabel).assertIsOff()
    }

    /** Unchecking one co-admin in Step 1 keeps another selected co-admin's flag intact. */
    @Test fun stepOnePartialUncheckPreservesOtherInitialAdmins() {
        val adaHex = "b".repeat(64)
        val graceHex = "c".repeat(64)
        val state = state()
        val ada = RecipientSearch.Candidate(adaHex, "Ada", "npub1ada")
        val grace = RecipientSearch.Candidate(graceHex, "Grace", "npub1grace")
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupFlow(state, { _, _ -> }, {}, initialMembers = listOf(ada, grace))
            }
        }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        val adaToggle = "${context.getString(R.string.admin)}, Ada"
        val graceToggle = "${context.getString(R.string.admin)}, Grace"
        composeRule.onNodeWithContentDescription(adaToggle).performClick()
        composeRule.onNodeWithContentDescription(graceToggle).performClick()
        composeRule.onNodeWithContentDescription(adaToggle).assertIsOn()
        composeRule.onNodeWithContentDescription(graceToggle).assertIsOn()

        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("new_group.person.$adaHex").performClick()
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithContentDescription(adaToggle).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(graceToggle).assertIsOn()
    }

    /** Step 2 failure recovery removes the failing co-admin from both members and initialAdmins on retry. */
    @Test fun stepTwoFailureRecoveryPrunesInitialAdminAndOmitsFromRetryCreate() {
        val adaHex = "b".repeat(64)
        val graceHex = "c".repeat(64)
        val capturedMembers = CopyOnWriteArrayList<List<String>>()
        val capturedAdmins = CopyOnWriteArrayList<List<String>>()
        val createCalls = AtomicInteger()
        val runtime =
            createFailureRuntime(createCalls, capturedMembers, capturedAdmins) { attempt ->
                when (attempt) {
                    1 -> throw MarmotKitException.MissingKeyPackage(adaHex, MissingKeyPackageReasonFfi.NOT_FOUND)
                    else -> throw MarmotKitException.Runtime("transient relay timeout")
                }
            }
        val state = appStateWithNative(runtime)
        val ada = RecipientSearch.Candidate(adaHex, "Ada", "npub1ada")
        val grace = RecipientSearch.Candidate(graceHex, "Grace", "npub1grace")
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupFlow(state, { _, _ -> }, {}, initialMembers = listOf(ada, grace))
            }
        }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Retry Crew")
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada").performClick()
        composeRule.onNodeWithTag("group_setup.create").performClick()
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            createCalls.get() == 1
        }
        composeRule.onNodeWithTag("group_setup.removeFailedRecipient").assertIsDisplayed().performClick()
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            createCalls.get() == 2
        }
        assertEquals(listOf(listOf(adaHex, graceHex), listOf(graceHex)), capturedMembers.toList())
        assertEquals(listOf(listOf(adaHex), emptyList()), capturedAdmins.toList())
    }

    /** Removing the sole failing co-admin leaves a solo roster without auto-creating and prunes their Admin flag. */
    @Test fun stepTwoRemovingSoleFailingCoAdminWaitsForSoloCreateAndPrunesFlag() {
        val adaHex = "b".repeat(64)
        val capturedMembers = CopyOnWriteArrayList<List<String>>()
        val capturedAdmins = CopyOnWriteArrayList<List<String>>()
        val createCalls = AtomicInteger()
        val runtime =
            createFailureRuntime(createCalls, capturedMembers, capturedAdmins) {
                throw MarmotKitException.MissingKeyPackage(adaHex, MissingKeyPackageReasonFfi.NOT_FOUND)
            }
        val state = appStateWithNative(runtime)
        val draft = NewGroupDraft()
        val selected = mutableStateListOf(RecipientSearch.Candidate(adaHex, "Ada", "npub1ada"))
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupSetupScreen(
                    appState = state,
                    members = selected,
                    onBack = {},
                    onCreateCompletedOpen = { _, _ -> },
                    draft = draft,
                    onRemoveMember = { hex ->
                        val key = canonicalMemberHex(hex)
                        selected.removeAll { canonicalMemberHex(it.accountIdHex) == key }
                    },
                )
            }
        }
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Solo After Failure")
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada").performClick()
        assertEquals(setOf(adaHex), draft.initialAdminIds)

        composeRule.onNodeWithTag("group_setup.create").performClick()
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            createCalls.get() == 1
        }
        composeRule.onNodeWithTag("group_setup.removeFailedRecipient").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, createCalls.get())
        assertTrue(selected.isEmpty())
        assertTrue(draft.initialAdminIds.isEmpty())
        composeRule.onNodeWithText(context.getString(R.string.group_create_solo)).assertIsDisplayed()
    }

    /** Seeded initialMembers excludes the active creator and never renders an Admin switch for them. */
    @Test fun initialMembersExcludesCreatorAndOmitsAdminSwitch() {
        val selfHex = "a".repeat(64)
        val adaHex = "b".repeat(64)
        val state = state()
        val self = RecipientSearch.Candidate(selfHex.uppercase(), "Creator", "npub1self")
        val ada = RecipientSearch.Candidate(adaHex, "Ada", "npub1ada")
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupFlow(state, { _, _ -> }, {}, initialMembers = listOf(self, ada))
            }
        }
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Creator").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada").assertIsDisplayed()
    }

    /** Switching accounts blocks a captured production Admin switch callback in the same frame. */
    @Test fun accountSwitchRejectsCapturedAdminToggle() = capturedAdminToggle("account")

    /** Sign-out blocks a captured production Admin switch callback before recomposition. */
    @Test fun signOutRejectsCapturedAdminToggle() = capturedAdminToggle("signOut")

    /** Wipe blocks a captured production Admin switch callback in the same frame. */
    @Test fun wipeRejectsCapturedAdminToggle() = capturedAdminToggle("wipe")

    /** Replacing the native runtime blocks a captured production Admin switch callback. */
    @Test fun runtimeReplacementRejectsCapturedAdminToggle() = capturedAdminToggle("runtime")

    /** Leaving setup synchronously disposes the screen before a stale Admin switch callback can mutate draft. */
    @Test fun backThenSameFrameAdminToggleCannotMutateDraft() = capturedAdminToggle("back")

    /** Committing a canonical retry ID locks the draft before recomposition disables the Admin switch. */
    @Test fun canonicalRetryLockRejectsCapturedAdminToggle() = capturedAdminToggle("retryLock")

    /** Renders production [NewGroupSetupScreen], captures the switch click, changes owner/lock, and invokes it. */
    private fun capturedAdminToggle(change: String) {
        val state = state()
        val draft = NewGroupDraft()
        val ada = RecipientSearch.Candidate("b".repeat(64), "Ada", "npub1ada")
        var backs = 0
        composeRule.setUiOtherContent {
            NewGroupSetupScreen(
                appState = state,
                members = listOf(ada),
                onBack = { backs++ },
                onCreateCompletedOpen = { _, _ -> },
                draft = draft,
            )
        }
        val toggleAction =
            composeRule
                .onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val backAction =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.back))
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            when (change) {
                "account" -> state.replaceActiveAccountForTest("second")
                "signOut" -> state.signOutInProgress = true
                "wipe" -> state.wipeInProgress = true
                "runtime" -> {
                    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
                    field.isAccessible = true
                    (field.get(state) as MutableIntState).intValue++
                }
                "back" -> backAction()
                "retryLock" -> draft.retryGroupIdHex = "canonical-group"
            }
            toggleAction()
            assertTrue("Expected $change to block initialAdminIds mutation", draft.initialAdminIds.isEmpty())
        }
        assertEquals(if (change == "back") 1 else 0, backs)
    }

    /** External submission callbacks may supersede the account synchronously; no native work may then start. */
    @Test fun submissionCallbackAccountChangeBlocksNativeCreate() {
        val state = state()
        var submitted = 0
        composeRule.setUiOtherContent {
            NewGroupSetupScreen(state, emptyList(), {}, { _, _ -> }, onCreateSubmitted = {
                submitted++
                state.replaceActiveAccountForTest("second")
                9L
            })
        }
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Team")
        val action =
            composeRule
                .onNodeWithTag("group_setup.create")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            action()
            action()
        }
        assertEquals(1, submitted)
        assertFalse(state.hasActiveChatCreateOpenTiming())
    }

    /** Closing and reopening the camera never admits its previous session's result or dismiss callback. */
    @Test fun closeReopenScannerRejectsOldCallbacks() {
        val state = state()
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        var dismiss: (() -> Unit)? = null
        var scan: ((String) -> Unit)? = null
        composeRule.setUiOtherContent {
            NewGroupRecipientPickerScreen(state, selected, {}, {}, scannerContent = { close, deliver ->
                dismiss = close
                scan = deliver
            })
        }
        val scanLabel = context.getString(R.string.scan_qr_code)
        composeRule.onNodeWithContentDescription(scanLabel).performClick()
        composeRule.waitForIdle()
        val oldClose = checkNotNull(dismiss)
        val oldScan = checkNotNull(scan)
        composeRule.runOnIdle { oldClose() }
        composeRule.onNodeWithContentDescription(scanLabel).performClick()
        composeRule.waitForIdle()
        val currentScan = checkNotNull(scan)
        val npub = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
        composeRule.runOnIdle {
            oldClose()
            oldScan(npub)
        }
        assertEquals("", text("new_group.search"))
        composeRule.runOnIdle {
            currentScan(npub)
            oldScan("ignored")
        }
        composeRule.waitUntil(5_000) { text("new_group.search") == npub }
        assertEquals(npub, text("new_group.search"))
        assertEquals(0, selected.size)
    }

    /** Captures the actual native person row, changes the live owner, then invokes within the same UI frame. */
    private fun capturedSelection(change: String) {
        val state = appStateWithDirectChat(GROUP_A, PEER_A)
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        var leaves = 0
        composeRule.setContent {
            WhiteNoiseTheme { NewGroupRecipientPickerScreen(state, selected, { leaves++ }, { leaves++ }) }
        }
        val select =
            composeRule
                .onNodeWithTag("new_group.person.$PEER_A")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val leave =
            if (change == "back") {
                composeRule.onNodeWithContentDescription(context.getString(R.string.back))
            } else {
                composeRule.onNodeWithTag("new_group.continue")
            }
        val leaveAction = leave.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        composeRule.runOnIdle {
            when (change) {
                "account" -> state.replaceActiveAccountForTest("second")
                "signOut" -> state.signOutInProgress = true
                "wipe" -> state.wipeInProgress = true
                "runtime" -> {
                    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
                    field.isAccessible = true
                    (field.get(state) as MutableIntState).intValue++
                }
                else -> leaveAction()
            }
            select()
            assertEquals(0, selected.size)
        }
        assertEquals(if (change in listOf("continue", "back")) 1 else 0, leaves)
    }

    /** Reads editable value rather than a field label. */
    private fun text(tag: String): String =
        composeRule
            .onNodeWithTag(tag)
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text

    /** Existing host-only state fixture; no provider or native create is simulated. */
    private fun state() =
        emptyAppState(
            accounts = listOf(testAccount("first", "a".repeat(64)), testAccount("second", "c".repeat(64))),
            activeAccountRef = "first",
            accountIdHex = { reference -> TestNip19.npubToHex(reference) },
        )

    /** Builds an AppState backed by an injected native runtime for causal recovery tests. */
    private fun appStateWithNative(native: MarmotInterface): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ref -> if (ref == "first") "a".repeat(64) else ref },
            accounts = listOf(AccountSummaryFfi("first", "a".repeat(64), true, false, false, true, false)),
            activeAccountRef = "first",
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            initialMarmotRuntime = AppMarmotRuntime("new-group-ownership-test", native),
            marmotIoDispatcher = Dispatchers.IO,
            marmotTransferDispatcher = Dispatchers.IO,
        )

    /** Records members and initialAdmins passed to createGroupWithOptionsDetailed before invoking [onAttempt]. */
    @Suppress("UNCHECKED_CAST")
    private fun createFailureRuntime(
        createCalls: AtomicInteger,
        capturedMembers: CopyOnWriteArrayList<List<String>>,
        capturedAdmins: CopyOnWriteArrayList<List<String>>,
        onAttempt: (Int) -> DetailedGroupCreationResultFfi,
    ): MarmotInterface {
        val delegate =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "listMedia" -> emptyList<Any>()
                    "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
                    "toString" -> "NewGroupOwnershipNative"
                    "hashCode" -> 1
                    "equals" -> false
                    else -> error("Unexpected native call ${method.name}")
                }
            } as MarmotInterface
        return object : MarmotInterface by delegate {
            override suspend fun createGroupWithOptionsDetailed(
                accountRef: String,
                name: String,
                memberRefs: List<String>,
                options: CreateGroupOptionsFfi,
            ): DetailedGroupCreationResultFfi {
                capturedMembers += memberRefs
                capturedAdmins += options.initialAdmins
                val attempt = createCalls.incrementAndGet()
                return onAttempt(attempt)
            }
        }
    }
}
