package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.BulkLeavePreparation
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.foldGroup
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureDecision
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureSuccessor
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureTarget
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureUi
import dev.ipf.whitenoise.android.ui.chats.DepartureChoice
import dev.ipf.whitenoise.android.ui.chats.DepartureRoster
import dev.ipf.whitenoise.android.ui.chats.PendingChatDeparture
import dev.ipf.whitenoise.android.ui.chats.bulkLeaveCallbacks
import dev.ipf.whitenoise.android.ui.chats.departureCallbacks
import dev.ipf.whitenoise.android.ui.chats.departurePreparation
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Exercise all three entrances to the transfer picker, including live identity and eligibility changes. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupTransferAdminPickerScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val self = detailsMember(DETAILS_SELF_HEX, local = true)
    private val bob = detailsMember(REVIEW_FIRST_MEMBER_HEX)
    private val nora = detailsMember(REVIEW_SECOND_MEMBER_HEX)
    private val group = detailsGroup()
    private var timeout = false
    private val state =
        emptyAppState(
            profiles = mutableMapOf(bob.memberIdHex to profile("Bob")),
            accounts = listOf(testAccount(DETAILS_ACCOUNT_REF, DETAILS_SELF_HEX)),
            activeAccountRef = DETAILS_ACCOUNT_REF,
            accountIdHex = { input ->
                if (timeout) awaitCancellation()
                bob.memberIdHex.takeIf { input == REVIEW_FIRST_MEMBER_NPUB }
            },
            npubPresentationReader = { hex -> REVIEW_FIRST_MEMBER_NPUB.takeIf { hex == bob.memberIdHex } },
        ).withGroupReviewActorNpub(bob.memberIdHex, REVIEW_FIRST_MEMBER_NPUB)
            .withGroupReviewActorNpub(nora.memberIdHex, REVIEW_SECOND_MEMBER_NPUB)
    private val conversation =
        detailsController(
            group,
            verifiedRoster = true,
            membersOverride = listOf(self, bob, nora),
            identity = GroupDetailsIdentityFixture(memberNames = mapOf(bob.memberIdHex to "Bob")),
            appStateOverride = state,
        ).controller
    private val chats = ChatsController(state, DETAILS_ACCOUNT_REF) { _, _ -> emptyList() }
    private val target = ChatDepartureTarget(group.groupIdHex, DETAILS_GROUP_NAME, false)
    private val decision = ChatDepartureDecision(target, listOf(bob, nora), DepartureRoster(chats, target.groupId))
    private val departure = ChatDepartureUi()
    private val search get() = composeRule.onNodeWithTag("entity.search")
    private val noraTag = "entity.choice.${nora.memberIdHex}"
    private val bobTag = "entity.choice.${bob.memberIdHex}"

    /** Removing a selected member dismisses the pending transfer confirmation. */
    @Test fun managementRechecksASelectedMemberBeforeConfirmation() {
        openDetailsPicker(leaving = false)
        checkHeldQueries { conversation.group = group.copy(admins = it) }
        search.performTextReplacement(REVIEW_SECOND_MEMBER_NPUB)
        composeRule.onNodeWithTag(noraTag).performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.runOnIdle { conversation.members = listOf(self, bob) }
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
    }

    /** Closing the picker after a rename leaves the group unchanged. */
    @Test fun leaveFromDetailsShowsTheNewNameAndCanCancel() {
        openDetailsPicker(leaving = true)
        checkHeldQueries { conversation.group = group.copy(admins = it) }
        capture("details_amoled")
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        search.assertDoesNotExist()
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
    }

    /** Bulk leave skips the group if the selected successor leaves before confirmation. */
    @Test fun bulkLeaveUsesTheSameRankingAndRejectsARemovedMember() {
        runBlocking {
            var eligible = listOf(bob, nora)
            val read = departure.prepare(chats, { it.departurePreparation() }) { _: String -> eligible }
            val prepared = read(target.groupId)
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            openBulkPicker()
            checkHeldQueries { admins ->
                eligible = listOf(bob, nora).filterNot { it.memberIdHex in admins }
                chats.groupRecordsById = mapOf(target.groupId to group.copy(admins = admins))
            }
            search.performTextReplacement(REVIEW_SECOND_MEMBER_NPUB)
            composeRule.onNodeWithTag(noraTag).performClick()
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
            assertFalse(pending.answer.isCompleted)
            composeRule.runOnIdle {
                eligible = listOf(bob)
                chats.applyLocalGroupDetails(group, listOf(self, bob))
            }
            composeRule.waitForIdle()
            assertTrue(pending.answer.isCompleted)
            assertNull(result.await())
            composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
            assertTrue(chats.memberSnapshotEvictions.isEmpty())
        }
    }

    /** A second local account without a profile can be found by the name displayed on its row. */
    @Test fun bulkLeaveFindsLocalAccountByLabel() {
        val localState =
            emptyAppState(
                accounts = state.accounts + testAccount("Work", nora.memberIdHex),
                activeAccountRef = DETAILS_ACCOUNT_REF,
            )
        val ui = ChatDepartureUi().also { it.decision = ChatDepartureDecision(target, listOf(bob, nora)) }
        composeRule.setFeatureShotContent { ChatDepartureSuccessor(ui, localState) }
        search.performTextReplacement("Work")
        composeRule.onNodeWithTag(noraTag).assert(hasText("Work")).assertIsDisplayed()
        composeRule.onNodeWithTag(bobTag).assertDoesNotExist()
    }

    /** Both bulk actions can confirm someone who joins after the search begins. */
    @Test fun leaveCanChooseANewMember() = checkNewMember(keepHistory = true)

    /** Leave and delete uses the same live list through its own departure callbacks. */
    @Test fun leaveAndDeleteCanChooseANewMember() = checkNewMember(keepHistory = false)

    /** A removal between the native read and the first frame supersedes the prepared result. */
    @Test fun removalDuringPreparationExcludesTheStaleCandidate() {
        runBlocking {
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val read = departure.prepare(chats, { it.departurePreparation() }) { _: String -> listOf(bob, nora) }
            val prepared = read(target.groupId)
            chats.applyLocalGroupDetails(group, listOf(self, bob))
            val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            openBulkPicker()
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
            assertEquals(bob, departure.selected)
            checkNotNull(departure.decision).answer.complete(null)
            assertNull(result.await())
        }
    }

    /** A removal followed by a rename must survive the gap between the preparation child and the chooser. */
    @Test fun evictionBeforeChooserKeepsTheRemoval() {
        runBlocking {
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val read = departure.prepare(chats, { it.departurePreparation() }) { _: String -> listOf(bob, nora) }
            val prepared = read(target.groupId)
            chats.applyLocalGroupDetails(group, listOf(self, bob))
            chats.foldGroup(group.copy(name = "Renamed"))
            assertFalse(chats.hasMemberSnapshot(target.groupId))
            val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            assertEquals(listOf(bob), pending.candidates())
            assertEquals(bob, departure.selected)
            pending.answer.complete(null)
            assertNull(result.await())
            assertTrue(chats.memberSnapshotEvictions.isEmpty())
        }
    }

    /** Exercise each production chooser with a controlled native preflight and a live controller update. */
    private fun checkNewMember(keepHistory: Boolean) {
        runBlocking {
            val request = PendingChatDeparture(emptyList(), chats, state, GroupTitleCopy("", { "" }, "Group"))
            val choose =
                if (keepHistory) {
                    bulkLeaveCallbacks(chats, departure, { true }, { false }).choose
                } else {
                    departureCallbacks(request, chats, departure, { true }, { false }).choose
                }
            val other = detailsMember("4".repeat(64))
            // Exercise a retained chat row for leave and an off-window group for leave and delete.
            if (keepHistory) {
                chats.applyChatListRow(
                    StateRecords.chatListRow(
                        groupIdHex = target.groupId,
                        conversationKind = ChatConversationKindFfi.GROUP,
                    ),
                )
            }
            chats.groupRecordsById = mapOf(target.groupId to group)
            chats.applyLocalGroupDetails(group, listOf(self, bob, other))
            var eligible = listOf(bob, other)
            val read = departure.prepare(chats, { it.departurePreparation() }) { _: String -> eligible }
            val prepared = read(target.groupId)
            val result = async(start = CoroutineStart.UNDISPATCHED) { choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            openBulkPicker()
            search.performTextReplacement(REVIEW_SECOND_MEMBER_HEX)
            composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
            val joined = listOf(self, bob, other, nora)
            val promoted = group.copy(admins = group.admins + nora.memberIdHex)
            composeRule.runOnIdle { chats.applyLocalGroupDetails(promoted, joined) }
            composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
            composeRule.runOnIdle {
                eligible = listOf(bob, other, nora)
                chats.applyLocalGroupDetails(group, joined)
            }
            composeRule.onNodeWithTag(noraTag).assertIsDisplayed().performClick()
            composeRule.runOnIdle {
                assertEquals(nora, departure.selected)
                assertEquals(nora, pending.current(nora))
            }
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
            composeRule.runOnIdle {
                assertEquals(keepHistory, chats.chatRows.any { it.groupIdHex == target.groupId })
                chats.foldGroup(group.copy(name = "Renamed"))
                assertFalse(chats.hasMemberSnapshot(target.groupId))
            }
            composeRule.waitForIdle()
            assertFalse(pending.answer.isCompleted)
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed().performClick()
            // ConfirmDialog delivers the choice after the popup's last exit frame.
            composeRule.waitForIdle()
            assertTrue(pending.answer.isCompleted)
            assertEquals(DepartureChoice.Selected(nora), result.await())
        }
    }

    /** Filter a new member immediately, then restore them if a delayed admin update was stale. */
    @Test fun delayedPromotionOfNewMemberRechecksTheHeldQuery() {
        runBlocking {
            val other = detailsMember("4".repeat(64))
            val initial = listOf(bob, other)
            val resume = CompletableDeferred<Unit>()
            var reads = 0
            chats.applyLocalGroupDetails(group, listOf(self) + initial)
            val read =
                departure.prepare(chats, { it.departurePreparation() }) { _: String ->
                    if (++reads == 1) {
                        initial
                    } else {
                        resume.await()
                        initial + nora
                    }
                }
            val prepared = read(target.groupId)
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val choice = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            try {
                openBulkPicker()
                search.performTextReplacement(REVIEW_SECOND_MEMBER_HEX)
                composeRule.runOnIdle { chats.applyLocalGroupDetails(group, listOf(self) + initial + nora) }
                composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
                composeRule.runOnIdle { chats.foldGroup(group.copy(admins = group.admins + nora.memberIdHex)) }
                composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
                assertEquals(2, reads)
                resume.complete(Unit)
                composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
                assertEquals(2, reads)
            } finally {
                resume.complete(Unit)
                pending.answer.complete(null)
            }
            assertNull(choice.await())
        }
    }

    /** A delayed rename cannot hide an eligible member under an unchanged search query. */
    @Test fun delayedRenameKeepsUnselectedSuccessor() = checkBrowsingRename(stillEligible = true)

    /** A real promotion hides the matching row without ending the search. */
    @Test fun promotionRemovesUnselectedSuccessor() = checkBrowsingRename(stillEligible = false)

    /** Exercise the production picker before the user has chosen either candidate. */
    private fun checkBrowsingRename(stillEligible: Boolean) {
        runBlocking {
            val earlier = group.copy(admins = group.admins + nora.memberIdHex)
            chats.applyLocalGroupDetails(earlier, listOf(self, bob, nora))
            var reads = 0
            val read =
                departure.prepare(chats, { it.departurePreparation() }) { _: String ->
                    reads++
                    if (reads == 1 || stillEligible) listOf(bob, nora) else listOf(bob)
                }
            val prepared = read(target.groupId)
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            try {
                openBulkPicker()
                search.performTextReplacement(REVIEW_SECOND_MEMBER_HEX)
                composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
                composeRule.runOnIdle { chats.foldGroup(earlier.copy(name = "Delayed rename")) }
                composeRule.waitForIdle()
                assertEquals(2, reads)
                assertFalse(pending.answer.isCompleted)
                assertNull(departure.selected)
                if (stillEligible) {
                    composeRule.onNodeWithTag(noraTag).assertIsDisplayed().performClick()
                    composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
                    assertEquals(nora, departure.selected)
                } else {
                    composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
                    search.performTextReplacement(REVIEW_FIRST_MEMBER_HEX)
                    composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
                }
            } finally {
                pending.answer.complete(null)
            }
            assertNull(result.await())
            assertTrue(chats.memberSnapshotEvictions.isEmpty())
        }
    }

    /** A queued rename still naming Nora as admin predates her step-down in the native preflight. */
    @Test fun delayedRenameCannotCancelANativeSuccessor() = checkDelayedRename(stillEligible = true)

    /** A real promotion confirmed by the second native read dismisses the stale confirmation. */
    @Test fun nativeRoleChangeCancelsThePendingSuccessor() = checkDelayedRename(stillEligible = false)

    /** Drive the real confirmation through both outcomes of a second native role check. */
    private fun checkDelayedRename(stillEligible: Boolean) {
        runBlocking {
            val earlier = group.copy(admins = group.admins + nora.memberIdHex)
            chats.applyLocalGroupDetails(earlier, listOf(self, nora))
            var reads = 0
            val read =
                departure.prepare(chats, { it.departurePreparation() }) { _: String ->
                    reads++
                    if (reads == 1 || stillEligible) listOf(nora) else emptyList()
                }
            val prepared = read(target.groupId)
            val callbacks = bulkLeaveCallbacks(chats, departure, { true }, { false })
            val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
            val pending = checkNotNull(departure.decision)
            openBulkPicker()
            val confirm = composeRule.onNodeWithTag("confirmation.confirm")
            confirm.assertIsDisplayed()
            composeRule.runOnIdle { chats.foldGroup(earlier.copy(name = "Delayed rename")) }
            composeRule.waitForIdle()
            assertEquals(2, reads)
            if (stillEligible) {
                assertFalse(pending.answer.isCompleted)
                confirm.assertIsDisplayed().performClick()
                composeRule.waitForIdle()
            }
            assertTrue(pending.answer.isCompleted)
            val expected =
                if (stillEligible) {
                    DepartureChoice.Selected(nora)
                } else {
                    DepartureChoice.Refreshed(BulkLeavePreparation.Ready)
                }
            assertEquals(expected, result.await())
        }
    }

    /** Pasting a public key finds the member even after the encoded key falls out of the cache. */
    @Test fun bulkLeaveResolvesAPastedNpubEvenAfterTheEncodingWasEvicted() {
        openBulkPicker()
        composeRule.runOnIdle { state.profiles.npubs.clear() }
        search.performTextReplacement(REVIEW_FIRST_MEMBER_NPUB)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(bobTag)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
    }

    /** A named member must remain searchable by part of an uncached key without typing a second time. */
    @Test fun bulkLeaveFindsAnUncachedPartialNpub() {
        checkUncachedKey(REVIEW_FIRST_MEMBER_NPUB.take(16))
    }

    /** An unavailable decoder falls back to local encoding without a query edit. */
    @Test fun bulkLeaveFindsAnUncachedKeyAfterDecoderTimeout() {
        timeout = true
        checkUncachedKey(REVIEW_FIRST_MEMBER_NPUB)
    }

    /** Wait for an exact match while the other named row stays filtered out. */
    private fun checkUncachedKey(query: String) {
        openBulkPicker()
        composeRule.runOnIdle { state.profiles.npubs.clear() }
        search.performTextReplacement(query)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(bobTag)).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasTestTag(noraTag)).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
    }

    /** A hex search still reaches the named member at large text sizes. */
    @Test fun bulkLeaveCanFindANamedMemberByHexAndCancelAtLargeText() {
        openBulkPicker(largeRtl = true)
        search.performTextReplacement(REVIEW_FIRST_MEMBER_HEX)
        composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        capture("bulk_dark_large_rtl")
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        assertSkipped()
    }

    /** Opens the group details picker for either a transfer or a departure. */
    private fun openDetailsPicker(leaving: Boolean) {
        composeRule.setFeatureShotContent(darkTheme = true, amoled = true) {
            GroupDetailsScreen(appState = state, controller = conversation, onBack = {}, onLeft = {})
        }
        if (leaving) {
            composeRule.onNodeWithText(context.getString(R.string.leave_group)).performScrollTo().performClick()
        } else {
            composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().performClick()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("entity.search")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Shows the pending departure decision with the requested layout direction and text size. */
    private fun openBulkPicker(largeRtl: Boolean = false) {
        if (departure.decision == null) departure.decision = decision
        composeRule.setFeatureShotContent(darkTheme = true, rtl = largeRtl, fontScale = if (largeRtl) 2f else 1f) {
            ChatDepartureSuccessor(departure, state)
        }
        composeRule.waitUntil(5_000) { state.contactDisplayNameCached(bob.memberIdHex) == "Bob" }
    }

    /** Keeps the query active while the profile, nickname and admin role change. */
    private fun checkHeldQueries(updateAdmins: (List<String>) -> Unit) {
        search.performTextReplacement("Nora")
        composeRule.onNodeWithText(context.getString(R.string.no_matches)).assertIsDisplayed()
        composeRule.runOnIdle {
            state.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(nora.memberIdHex, null, "Nora", null))
        }
        composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
        composeRule.runOnIdle { state.setContactNickname(nora.memberIdHex, "Sky") }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        composeRule.runOnIdle { state.setContactNickname(nora.memberIdHex, "Nora Lee") }
        composeRule.onNodeWithTag(noraTag).assert(hasText("Nora Lee")).assertIsDisplayed()
        composeRule.runOnIdle { updateAdmins(group.admins + nora.memberIdHex) }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        composeRule.runOnIdle { updateAdmins(group.admins) }
        composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
        for (key in listOf(REVIEW_FIRST_MEMBER_NPUB, REVIEW_FIRST_MEMBER_HEX.uppercase())) {
            search.performTextReplacement(key)
            composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
            composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        }
        search.performTextReplacement("n")
        val rows = composeRule.onAllNodes(hasTestTag(bobTag) or hasTestTag(noraTag)).fetchSemanticsNodes()
        assertTrue(rows.first().config[SemanticsProperties.TestTag] == noraTag)
        composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
    }

    /** Checks that the pending departure completed without choosing a successor. */
    private fun assertSkipped() {
        composeRule.waitForIdle()
        assertTrue(decision.answer.isCompleted)
        assertNull(runBlocking { decision.answer.await() })
    }

    /** Records the current transfer picker after live member updates. */
    private fun capture(name: String) {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/transfer_admin_$name.png")
    }
}
