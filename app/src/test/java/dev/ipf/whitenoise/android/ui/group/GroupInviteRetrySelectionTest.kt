package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.asTestPlanInviteResult
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.CONTACT_PICKER_CONFIRM_TAG
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.SELECTED_MEMBERS_CONFIRM_TAG
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupInviteRetrySelectionTest {
    @get:Rule val composeRule = createComposeRule()

    /** Confirms through Group Details with the commit held, then checks the exact failed Admin selection can retry. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detailsPickerShowsPendingMembersBeforeNativeAndKeepsFailedAdminSelection() {
        val fixture = Fixture()
        val peerName = publicPeerName()
        val detailsOpen = mutableStateOf(true)
        val releaseLock = CompletableDeferred<Unit>()
        val holder = holdGroupCommit(fixture.state, releaseLock)
        try {
            composeRule.setUiOtherContent(darkTheme = true, amoled = true) {
                val draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                if (detailsOpen.value) {
                    GroupDetailsScreen(
                        fixture.state,
                        fixture.controller,
                        onBack = { detailsOpen.value = false },
                        onLeft = {},
                        addMemberDraft = draft,
                    )
                }
            }
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            selectAdmin(peerName)
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            assertPendingMembersBeforeNative(fixture)
            composeRule.onRoot().captureRoboImage("src/test/snapshots/group_invite_local_pending_amoled.png")
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().assertIsEnabled()
            composeRule.runOnIdle {
                assertEquals(true, detailsOpen.value)
                releaseLock.complete(Unit)
            }
            awaitController { fixture.calls.size == 1 }
            // MDK now holds the call itself, and the next member change can still start.
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().assertIsEnabled()
            composeRule.runOnIdle { fixture.reply.complete(Unit) }
            awaitController { !fixture.controller.mutationInFlight }
            retryStagedAdminFromDetails(fixture, peerName)
        } finally {
            releaseLock.complete(Unit)
            fixture.reply.complete(Unit)
            runBlocking { holder.join() }
            fixture.controller.onCleared()
        }
    }

    /** Confirms through Chat, verifies the pending peer before native handoff and checks the Back destination. */
    @Test
    fun chatPickerShowsPendingAboveLongRosterAndOneBackReturnsToChat() {
        val fixture = Fixture(extraMembers = 20)
        val detailsOpen = mutableStateOf(true)
        val releaseLock = CompletableDeferred<Unit>()
        val holder = holdGroupCommit(fixture.state, releaseLock)
        try {
            composeRule.setUiOtherContent {
                val draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                if (detailsOpen.value) {
                    GroupDetailsScreen(
                        fixture.state,
                        fixture.controller,
                        onBack = { detailsOpen.value = false },
                        onLeft = {},
                        autoOpenAddMember = true,
                        addMemberDraft = draft,
                    )
                }
            }
            selectAdmin(publicPeerName())
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            assertPendingMembersBeforeNative(fixture)
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.runOnIdle {
                assertEquals(false, detailsOpen.value)
                releaseLock.complete(Unit)
            }
            awaitController { fixture.calls.size == 1 }
            composeRule.runOnIdle { fixture.reply.complete(Unit) }
            awaitController { !fixture.controller.mutationInFlight }
            assertEquals(listOf(listOf(PEER) to listOf(PEER)), fixture.calls)
        } finally {
            releaseLock.complete(Unit)
            fixture.reply.complete(Unit)
            runBlocking { holder.join() }
            fixture.controller.onCleared()
        }
    }

    /** Checks the mounted route and recipient while the prior change still owns the lock. */
    private fun assertPendingMembersBeforeNative(fixture: Fixture) {
        composeRule.onNodeWithTag("chat_info.members_screen").assertIsDisplayed()
        val pending = context.getString(R.string.invite_pending_plain)
        composeRule.onNode(hasText("Retry peer") and hasText(pending)).assertIsDisplayed()
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(listOf(PEER), fixture.controller.pendingInviteMemberRefs)
            assertEquals(emptyList<Pair<List<String>, List<String>>>(), fixture.calls)
        }
    }

    private fun publicPeerName(): String =
        dev.ipf.whitenoise.android.core.IdentityFormatter
            .short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)

    /** A partial success drops the person who joined from the draft and keeps the skipped one staged for a retry. */
    @Test
    fun partialSuccessKeepsOnlyTheSkippedRecipientStaged() {
        val fixture = Fixture(succeed = true)
        val peerName =
            dev.ipf.whitenoise.android.core.IdentityFormatter
                .short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
        lateinit var draft: GroupAddMemberDraft
        try {
            composeRule.setUiOtherContent {
                draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                GroupDetailsScreen(
                    fixture.state,
                    fixture.controller,
                    onBack = {},
                    onLeft = {},
                    addMemberDraft = draft,
                )
            }
            composeRule.runOnIdle {
                draft.selection += RecipientSearch.Candidate(SKIPPED, "", REVIEW_SECOND_MEMBER_NPUB)
            }
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            selectAdmin(peerName)
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            awaitController { fixture.calls.size == 1 }
            composeRule.runOnIdle { fixture.reply.complete(Unit) }
            // The native writer adds only PEER, as MDK does when a recipient has no usable key package.
            awaitController { !fixture.controller.mutationInFlight && draft.selection.size == 1 }
            composeRule.runOnIdle {
                assertEquals(
                    setOf(SKIPPED, PEER),
                    fixture.calls
                        .single()
                        .first
                        .toSet(),
                )
                assertEquals(listOf(SKIPPED), draft.selection.map { it.accountIdHex })
                assertEquals(emptyList<String>(), draft.adminSelection.toList())
            }
        } finally {
            fixture.reply.complete(Unit)
            fixture.controller.onCleared()
        }
    }

    /** The actual Details route saves the profile that its picker observed while the selection was open. */
    @Test
    fun restoredAddMembersKeepsThePublicClaimsObservedByTheDetailsPicker() {
        val fixture = Fixture()
        val restoration = StateRestorationTester(composeRule)
        val captured = profile("Captured name", name = "Captured name")
        val revised = profile("Updated name", name = "Updated name")
        lateinit var draft: GroupAddMemberDraft
        try {
            restoration.setContent {
                WhiteNoiseTheme {
                    draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                    GroupDetailsScreen(
                        fixture.state,
                        fixture.controller,
                        onBack = {},
                        onLeft = {},
                        addMemberDraft = draft,
                    )
                }
            }
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            composeRule.runOnIdle {
                fixture.state.profiles.applyAccountSwitchProfileSeed(
                    AccountSwitchProfileSeed(PEER, captured, captured.name, null),
                )
                draft.selection.add(
                    RecipientSearch.Candidate(
                        PEER,
                        checkNotNull(captured.name),
                        REVIEW_FIRST_MEMBER_NPUB,
                        searchProfile = captured,
                        cachedProfileAtSelection = captured,
                    ),
                )
            }
            composeRule.onNode(hasText("Captured name")).assertIsDisplayed()
            composeRule.runOnIdle {
                fixture.state.profiles.applyAccountSwitchProfileSeed(
                    AccountSwitchProfileSeed(PEER, revised, revised.name, null),
                )
            }
            composeRule.onNode(hasText("Updated name")).assertIsDisplayed()

            restoration.emulateSavedInstanceStateRestore()
            composeRule.runOnIdle {
                val restored = draft.selection.single()
                assertEquals("Updated name", restored.searchProfile?.name)
            }
        } finally {
            fixture.controller.onCleared()
        }
    }

    /** Details reopened after restoration show their body, and success clears the retained selection. */
    @Test
    fun restoredDetailsClearTheSelectionAfterThePendingNativeInvitationSucceeds() {
        val fixture = Fixture(succeed = true)
        val peerName =
            dev.ipf.whitenoise.android.core.IdentityFormatter
                .short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
        val restoration = StateRestorationTester(composeRule)
        val detailsOpen = mutableStateOf(true)
        try {
            restoration.setContent {
                WhiteNoiseTheme {
                    val draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                    if (detailsOpen.value) {
                        GroupDetailsScreen(
                            fixture.state,
                            fixture.controller,
                            onBack = { detailsOpen.value = false },
                            onLeft = {},
                            addMemberDraft = draft,
                        )
                    }
                }
            }
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            selectAdmin(peerName)
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            awaitController { fixture.calls.size == 1 }
            composeRule.runOnIdle { assertEquals(true, detailsOpen.value) }
            restoration.emulateSavedInstanceStateRestore()
            composeRule.onNodeWithTag("chat_info.members_screen").assertIsDisplayed()
            composeRule.runOnIdle { fixture.reply.complete(Unit) }
            awaitController { !fixture.controller.mutationInFlight }
            composeRule.runOnIdle {
                assertNull(fixture.controller.lastMutationError)
                assertEquals(listOf(ConversationTimelineTestIds.ACCOUNT_ID, PEER), fixture.controller.group.admins)
                assertEquals(2, fixture.controller.members.size)
            }
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            // A cleared selection shows no Selected filter and leaves Confirm unavailable.
            composeRule.onNodeWithTag("contact_picker.filter.selected").assertDoesNotExist()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
            assertEquals(listOf(listOf(PEER) to listOf(PEER)), fixture.calls)
        } finally {
            fixture.reply.complete(Unit)
            fixture.controller.onCleared()
        }
    }

    /**
     * Recreation while the invitation waits preserves Members and the admitted draft. Back still returns to Details,
     * and taking the commit lock afterwards cannot navigate again.
     */
    @Test
    fun backAfterRecreatingPendingMembersKeepsTheSelectionForRetry() {
        val fixture = Fixture()
        val peerName =
            dev.ipf.whitenoise.android.core.IdentityFormatter
                .short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
        val restoration = StateRestorationTester(composeRule)
        val detailsOpen = mutableStateOf(true)
        lateinit var draft: GroupAddMemberDraft
        // Another commit holds the group, so the invitation resolves its recipients and then waits to reserve it.
        val releaseLock = CompletableDeferred<Unit>()
        val holder = holdGroupCommit(fixture.state, releaseLock)
        try {
            restoration.setContent {
                WhiteNoiseTheme {
                    draft = rememberGroupAddMemberDraft(fixture.controller, fixture.state.activeAccountRef)
                    if (detailsOpen.value) {
                        GroupDetailsScreen(
                            fixture.state,
                            fixture.controller,
                            onBack = { detailsOpen.value = false },
                            onLeft = {},
                            addMemberDraft = draft,
                        )
                    }
                }
            }
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
            selectAdmin(peerName)
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            assertPendingMembersBeforeNative(fixture)
            restoration.emulateSavedInstanceStateRestore()
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().assertIsDisplayed()
            composeRule.runOnIdle {
                assertEquals(listOf(PEER), draft.selection.map { it.accountIdHex })
                assertEquals(listOf(PEER), draft.adminSelection.toList())
            }
            composeRule.runOnIdle { releaseLock.complete(Unit) }
            awaitController { fixture.calls.size == 1 }
            composeRule.runOnIdle { fixture.reply.complete(Unit) }
            awaitController { !fixture.controller.mutationInFlight }
            composeRule.runOnIdle { assertEquals(true, detailsOpen.value) }
            retryStagedAdminFromDetails(fixture, peerName)
        } finally {
            releaseLock.complete(Unit)
            fixture.reply.complete(Unit)
            runBlocking { holder.join() }
            fixture.controller.onCleared()
        }
    }

    /** Holds the fixture group's commit lock until [release] completes, returning once it is held. */
    private fun holdGroupCommit(
        state: WhiteNoiseAppState,
        release: CompletableDeferred<Unit>,
    ): Job {
        val held = CompletableDeferred<Unit>()
        val holder =
            CoroutineScope(Dispatchers.Default).launch {
                state.withGroupCommitLock("alice", ConversationTimelineTestIds.GROUP_ID) {
                    held.complete(Unit)
                    release.await()
                }
            }
        runBlocking { held.await() }
        return holder
    }

    /** Reopens the picker from details, checks the staged admin role survived and submits it again. */
    private fun retryStagedAdminFromDetails(
        fixture: Fixture,
        peerName: String,
    ) {
        composeRule.onNodeWithTag("chat_info.add_people").performScrollTo().performClick()
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        val adminLabel = context.getString(R.string.admin)
        composeRule.onNodeWithContentDescription("$adminLabel, $peerName").performScrollTo().assertIsOn()
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
        awaitController { fixture.calls.size == 2 && !fixture.controller.mutationInFlight }
        assertEquals(List(2) { listOf(PEER) to listOf(PEER) }, fixture.calls)
    }

    /**
     * Gives the invitation's background work time to complete while running the paused main looper for controller
     * updates. `waitUntil` alone does not run that looper.
     */
    private fun awaitController(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    /** Selects the named candidate and marks the retained invitation role as admin. */
    private fun selectAdmin(publicPeerName: String) {
        composeRule.onNode(hasSetTextAction()).performTextInput(PEER)
        // The typed key is looked up before its person is selected, and Confirm ignores taps until then.
        val confirmReady = hasTestTag(CONTACT_PICKER_CONFIRM_TAG) and isEnabled()
        awaitController { composeRule.onAllNodes(confirmReady).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNodeWithTag("group.members.review.dialog").assertExists()
        composeRule
            .onAllNodes(hasText("Retry peer") and hasAnyAncestor(hasTestTag("group.members.review.dialog")))
            .assertCountEquals(0)
        val rawPeerName =
            dev.ipf.whitenoise.android.core.IdentityFormatter
                .short(PEER, prefix = 10, suffix = 8)
        composeRule
            .onAllNodes(hasText(rawPeerName) and hasAnyAncestor(hasTestTag("group.members.review.dialog")))
            .assertCountEquals(0)
        val adminLabel = context.getString(R.string.admin)
        composeRule.onNodeWithContentDescription("$adminLabel, $publicPeerName").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("$adminLabel, $publicPeerName").assertIsOn()
    }

    private class Fixture(
        succeed: Boolean = false,
        extraMembers: Int = 0,
    ) {
        val reply = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<Pair<List<String>, List<String>>>()
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { if (it == "alice") ConversationTimelineTestIds.ACCOUNT_ID else it },
                accounts = listOf(UiOtherFixtures.account("alice", ConversationTimelineTestIds.ACCOUNT_ID)),
                activeAccountRef = "alice",
                profileReader = { null },
            )
        private var snapshot =
            groupConversationSnapshotFixture("Timeline group", admin = true).let { seed ->
                val self = seed.details.members.single()
                val others =
                    List(extraMembers) { index ->
                        self.copy(
                            memberIdHex = (index + 2).toString(16).padStart(64, '0'),
                            account = null,
                            local = false,
                            isSelf = false,
                            isAdmin = false,
                            npub = "",
                        )
                    }
                seed.copy(
                    details =
                        seed.details.copy(
                            members = seed.details.members + others,
                            mlsState = seed.details.mlsState.copy(memberCount = (1 + extraMembers).toUInt()),
                        ),
                )
            }
        val controller =
            ConversationController(
                appState = state,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        snapshot.details.members.map { AppGroupMemberRecordFfi(it.memberIdHex, it.account, it.local) },
                    ),
                groupSnapshotReader = { _, _ -> snapshot },
                initialAdminInviteWriter = { _, _, members, admins, _ ->
                    calls += members.toList() to admins.toList()
                    reply.await()
                    if (!succeed) error("native commit rejected")
                    val details = snapshot.details
                    val self = details.members.single()
                    snapshot =
                        snapshot.copy(
                            details =
                                details.copy(
                                    group = details.group.copy(admins = details.group.admins + admins),
                                    members =
                                        details.members +
                                            self.copy(
                                                memberIdHex = PEER,
                                                account = null,
                                                local = false,
                                                isSelf = false,
                                                isAdmin = PEER in admins,
                                            ),
                                    mlsState = details.mlsState.copy(memberCount = 2u),
                                ),
                        )
                    GroupMutationResultFfi(
                        SendSummaryFfi(
                            1u,
                            emptyList(),
                            SendAcceptDispositionFfi.PUBLISHED,
                            SendMaintenanceDispositionFfi.READY,
                        ),
                        snapshot.details,
                        snapshot.managementState.copy(isLastAdmin = admins.isEmpty()),
                    ).asTestPlanInviteResult(members)
                },
            )

        init {
            state.profiles.npubs.put(PEER, REVIEW_FIRST_MEMBER_NPUB)
            state.setContactNickname(PEER, "Retry peer")
        }
    }

    private companion object {
        val context: Context = ApplicationProvider.getApplicationContext()
        const val PEER = REVIEW_FIRST_MEMBER_HEX
        const val SKIPPED = REVIEW_SECOND_MEMBER_HEX
    }
}
