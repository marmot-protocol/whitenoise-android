package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.CreateGroupOptionsFfi
import dev.ipf.marmotkit.CreatedGroupFfi
import dev.ipf.marmotkit.DetailedGroupCreationResultFfi
import dev.ipf.marmotkit.DirectConversationOptionsFfi
import dev.ipf.marmotkit.ExistingDirectConversationFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.TestNip19
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Leaving New message or New group while MDK still creates the chat, with the native create held open (#5932). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class LeaveWhileCreatingTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val native = HeldNative()
    private val state = state()
    private var leaves by mutableIntStateOf(0)
    private var closes by mutableIntStateOf(0)
    private var opened by mutableIntStateOf(0)

    /** Back leaves New group for the chat list at once, and the group that is created later does not open. */
    @Test fun backLeavesNewGroupAndTheFinishedGroupDoesNotOpen() {
        startGroup()
        back()
        assertEquals(1, leaves)
        assertEquals(0, closes)
        native.finish(Result.failure(MarmotKitException.CreatedGroupProjectionUnavailable("ab".repeat(32))))
        settle()
        assertEquals(1, native.creates.get())
        assertEquals(0, opened)
        assertNull(state.toast)
    }

    /** A group that is created with an open-ready row still does not open; only who was not added is said. */
    @Test fun aGroupCreatedAfterLeavingDoesNotOpen() {
        startGroup()
        back()
        native.finish(Result.success(CREATED))
        // The notice is shown right before the group would open.
        composeRule.waitUntil(WAIT_MS) { settled { state.currentPartialNotice() != null } }
        composeRule.waitForIdle()
        assertEquals(1, leaves)
        assertEquals(0, opened)
        assertNull(state.toast)
    }

    /** A group that fails after the user left is named once in a notice. */
    @Test fun aGroupThatFailsAfterLeavingIsNamedOnce() {
        startGroup()
        back()
        native.finish(Result.failure(missingKey()))
        composeRule.waitUntil(WAIT_MS) { settled { state.toast != null } }
        assertEquals(notice(GROUP_NAME), state.toast?.title)
        state.clearToast()
        settle()
        assertNull(state.toast)
    }

    /** When no relay confirmed the group, the notice does not claim that it was not created. */
    @Test fun aGroupOfUnknownOutcomeIsNotCalledFailed() {
        startGroup()
        back()
        native.finish(Result.failure(MarmotKitException.Publish("publish timed out after 30s")))
        composeRule.waitUntil(WAIT_MS) { settled { state.toast != null } }
        val title = AppText.Resource(R.string.chat_create_unconfirmed_after_leaving, listOf(GROUP_NAME))
        assertEquals(title, state.toast?.title)
        assertEquals(AppText.Resource(R.string.chat_create_outcome_unknown), state.toast?.detail)
    }

    /** Another account never sees the failure of a creation it did not start. */
    @Test fun aFailureIsNotShownToAnotherAccount() {
        startGroup()
        back()
        composeRule.runOnIdle { state.replaceActiveAccountForTest("second") }
        native.finish(Result.failure(missingKey()))
        settle()
        assertNull(state.toast)
    }

    /** A group's failure is dropped when the user went to another account and came back. */
    @Test fun aGroupFailureIsDroppedAfterSwitchingAwayAndBack() {
        startGroup()
        back()
        switchAwayAndBack()
        native.finish(Result.failure(missingKey()))
        settle()
        assertNull(state.toast)
    }

    /** Creating the same group again while the first is still running says so and creates nothing. */
    @Test fun theSameGroupIsNotCreatedTwice() {
        var visit by mutableIntStateOf(0)
        composeRule.setContent { WhiteNoiseTheme { key(visit) { GroupFlow() } } }
        create()
        back()
        visit = 1
        create(waitForNative = false)
        composeRule.onNodeWithText(context.getString(R.string.group_create_still_running)).assertExists()
        assertEquals(1, native.creates.get())

        native.finish(Result.failure(missingKey()))
        composeRule.waitUntil(WAIT_MS) { settled { state.toast != null } }
        composeRule.onNodeWithTag("group_setup.create").performClick()
        composeRule.waitUntil(WAIT_MS) { settled { native.creates.get() == 2 } }
    }

    /** Staying on the screen still shows the failure there, without a notice. */
    @Test fun stayingShowsTheFailureOnTheScreen() {
        startGroup()
        native.finish(Result.failure(missingKey()))
        composeRule.waitUntil(WAIT_MS) {
            settled {
                composeRule.onAllNodesWithTag("group_setup.removeFailedRecipient").fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertNull(state.toast)
    }

    /** Back leaves New message while a direct chat is being created, and a later failure names the person. */
    @Test fun backLeavesNewMessageAndALaterFailureNamesThePerson() {
        startDirectChat()
        back()
        assertEquals(1, leaves)
        native.finish(Result.failure(missingKey()))
        composeRule.waitUntil(WAIT_MS) { settled { state.toast != null } }
        assertEquals(R.string.chat_create_failed_after_leaving, (state.toast?.title as AppText.Resource).resId)
        assertEquals(1, native.creates.get())
        assertEquals(0, opened)
    }

    /** Another account never sees the failure of a direct chat it did not start. */
    @Test fun aDirectChatFailureIsNotShownToAnotherAccount() {
        startDirectChat()
        back()
        composeRule.runOnIdle { state.replaceActiveAccountForTest("second") }
        native.finish(Result.failure(missingKey()))
        settle()
        assertNull(state.toast)
    }

    /** Nor does it appear while the other account is still being selected. */
    @Test fun aDirectChatFailureIsNotShownDuringASwitch() {
        startDirectChat()
        back()
        composeRule.runOnIdle { state.accountSwitchHandoff.beginRequest("second") }
        native.finish(Result.failure(missingKey()))
        settle()
        assertNull(state.toast)
    }

    /** A direct chat's failure is dropped when the user went to another account and came back. */
    @Test fun aDirectChatFailureIsDroppedAfterSwitchingAwayAndBack() {
        startDirectChat()
        back()
        switchAwayAndBack()
        native.finish(Result.failure(missingKey()))
        settle()
        assertNull(state.toast)
    }

    /** A direct chat created after the user left stays in the list instead of opening. */
    @Test fun aDirectChatFinishedAfterLeavingDoesNotOpen() {
        startDirectChat()
        back()
        native.finish(Result.failure(MarmotKitException.CreatedGroupProjectionUnavailable("ab".repeat(32))))
        settle()
        assertEquals(0, opened)
        assertNull(state.toast)
    }

    /** The same for a direct chat whose details can be read. */
    @Test fun aDirectChatCreatedAfterLeavingDoesNotOpen() {
        startDirectChat()
        back()
        native.finish(Result.success(CREATED))
        composeRule.waitUntil(WAIT_MS) { settled { native.detailReads.get() > 0 } }
        settle()
        assertEquals(0, opened)
        assertNull(state.toast)
    }

    /** New group with one picked person, counting how it is left. It is gone once the user left, as in the app. */
    @Composable
    private fun GroupFlow() {
        var shown by remember { mutableStateOf(true) }
        if (!shown) return
        NewGroupFlow(
            state,
            onCreateCompletedOpen = { _, _ -> opened++ },
            onClose = { closes++ },
            initialMembers = listOf(RecipientSearch.Candidate(PEER, "Ada", "npub1ada")),
            onLeaveWhileCreating = {
                leaves++
                shown = false
            },
        )
    }

    /** Opens New group and starts creating it. */
    private fun startGroup() {
        composeRule.setContent { WhiteNoiseTheme { GroupFlow() } }
        create()
    }

    /** Names the group and taps Create, then waits until MDK's create is held. */
    private fun create(waitForNative: Boolean = true) {
        composeRule.onNodeWithTag("new_group.continue").performClick()
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement(GROUP_NAME)
        composeRule.onNodeWithTag("group_setup.create").performClick()
        if (waitForNative) composeRule.waitUntil(WAIT_MS) { settled { native.creates.get() == 1 } }
        composeRule.waitForIdle()
    }

    /** Opens New chat and starts a chat with the person of [NPUB]. */
    private fun startDirectChat() {
        var shown by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                if (shown) {
                    NewMessageScreen(state, onBack = {
                        leaves++
                        shown = false
                    }, onNewGroup = {}, onOpenConversation = { _, _ -> opened++ })
                }
            }
        }
        composeRule.onNodeWithTag("new_message.searchField").performTextReplacement(NPUB)
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithTag("creation.person.$NPUB_HEX").fetchSemanticsNodes().isNotEmpty() }
        }
        composeRule.onNodeWithTag("creation.person.$NPUB_HEX").performClick()
        composeRule.waitUntil(WAIT_MS) { settled { native.creates.get() == 1 } }
    }

    /** Selects the second account and then the first one again. */
    private fun switchAwayAndBack() {
        composeRule.runOnIdle {
            for (account in listOf("second", "first")) {
                val request = state.accountSwitchHandoff.beginRequest(account)
                state.replaceActiveAccountForTest(account)
                state.accountSwitchHandoff.finishRequest(request)
            }
        }
    }

    /** Taps the back arrow. */
    private fun back() {
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.waitForIdle()
    }

    /** Delivers native results waiting for the main looper, then evaluates [condition]. */
    private fun settled(condition: () -> Boolean): Boolean {
        ShadowLooper.idleMainLooper()
        return condition()
    }

    /** Gives a finished native call time to reach the main thread before asserting that nothing happened. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            Thread.sleep(SETTLE_MS)
            ShadowLooper.idleMainLooper()
        }
        composeRule.waitForIdle()
    }

    /** MDK refusing [PEER], who has no key package. */
    private fun missingKey() = MarmotKitException.MissingKeyPackage(PEER, MissingKeyPackageReasonFfi.NOT_FOUND)

    /** The notice that the chat with [name] could not be created. */
    private fun notice(name: String) = AppText.Resource(R.string.chat_create_failed_after_leaving, listOf(name))

    /** Two signed-in accounts over the held native client, the first one active. */
    private fun state(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            // Like MDK, accepts a key that is already hex.
            accountIdHexResolver = { ref -> TestNip19.npubToHex(ref) ?: ref.takeIf { it == NPUB_HEX } },
            accounts = listOf(account("first", "a"), account("second", "c")),
            activeAccountRef = "first",
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            initialMarmotRuntime = AppMarmotRuntime("leave-while-creating-test", native.engine),
            marmotIoDispatcher = Dispatchers.IO,
            marmotTransferDispatcher = Dispatchers.IO,
        ).also { it.attachChatsController(ChatsController(it, "first") { _, _ -> emptyList() }) }

    /** A signed-in local account whose id repeats [digit]. */
    private fun account(
        label: String,
        digit: String,
    ) = AccountSummaryFfi(label, digit.repeat(64), true, false, false, true, false)

    /** Holds every create until [finish], serves the created chat, and fails every other native call. */
    private class HeldNative {
        val creates = AtomicInteger()
        val detailReads = AtomicInteger()

        @Volatile private var result = CompletableDeferred<String>()
        val engine: MarmotInterface =
            object : MarmotInterface by unavailable() {
                /** Says that no direct chat exists yet, the only answer that allows creating one. */
                override suspend fun existingDirectConversation(
                    accountRef: String,
                    peerAccountId: String,
                ): ExistingDirectConversationFfi? = null

                /** Counts the creation, then returns the held group without [PEER], who has no inbox. */
                override suspend fun createGroupWithOptionsDetailed(
                    accountRef: String,
                    name: String,
                    memberRefs: List<String>,
                    options: CreateGroupOptionsFfi,
                ): DetailedGroupCreationResultFfi {
                    creates.incrementAndGet()
                    val groupId = result.await()
                    val row = StateRecords.chatListRow(groupId, title = name, groupName = name, updatedAt = 0uL)
                    val skipped = MemberResolutionOutcomeFfi(PEER, MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u)
                    return DetailedGroupCreationResultFfi(CreatedGroupFfi(groupId, row), listOf(skipped))
                }

                /** Counts the read and describes the created chat. */
                override suspend fun groupDetails(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupDetailsFfi = createdDetails(groupIdHex).also { detailReads.incrementAndGet() }

                /** Counts the creation, then returns the held group id. */
                override suspend fun startDirectConversationWithOptions(
                    accountRef: String,
                    peerAccountId: String,
                    options: DirectConversationOptionsFfi,
                ): String {
                    creates.incrementAndGet()
                    return result.await()
                }
            }

        /** Lets the held create end with [outcome]. */
        fun finish(outcome: Result<String>) {
            outcome.onSuccess(result::complete).onFailure(result::completeExceptionally)
        }

        /** A settled chat with only this account's own member entry. */
        private fun createdDetails(groupIdHex: String) =
            GroupDetailsFfi(
                mlsState =
                    AppGroupMlsStateFfi(
                        groupIdHex = groupIdHex,
                        protocolProfile = AppProtocolProfileFfi.CURRENT,
                        lifecycleState = GroupLifecycleStateFfi.STABLE,
                        epoch = 0uL,
                        memberCount = 1u,
                        unrecoverable = false,
                        requiredAppComponents = emptyList(),
                        disbandingEnabled = false,
                        disbanding = false,
                        disbandingBlockers = emptyList(),
                        disbandRequest = null,
                        encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                    ),
                group = UiOtherFixtures.groupRecord(groupIdHex, "03".repeat(32)),
                members = listOf(GroupMemberDetailsFfi("a".repeat(64), "first", true, true, true, "npub1me", "Me")),
            )

        /** A native client that refuses every call this fixture does not serve. */
        private fun unavailable() =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "HeldNative"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
                }
            } as MarmotInterface
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val SETTLE_ROUNDS = 5
        const val SETTLE_MS = 20L
        const val GROUP_NAME = "Book club"
        val CREATED = "ab".repeat(32)
        val PEER = "b".repeat(64)
        const val NPUB = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
        val NPUB_HEX = requireNotNull(TestNip19.npubToHex(NPUB))
    }
}
