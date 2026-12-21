package dev.ipf.whitenoise.android.ui.profile

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ProfileGroupInvitePhase
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupPickerLoadState
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.asTestInviteResult
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundCoordinator
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.member
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation

/** End-to-end UI tests for per-group Admin switches and immediate chat-list return on both Add-to-groups entries. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ProfileAddToGroupsBackgroundFlowTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** Per-group Admin switches start off, survive review cancel, clear on deselect, and flow into onAdd. */
    @Test fun adminSwitchesDefaultOffRetainOnCancelAndClearOnDeselect() {
        val state =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { ref -> ref.takeIf { it == TARGET_NPROFILE }?.let { TARGET_HEX } },
            )
        var submitted: List<ProfileGroupInviteTarget>? = null
        composeRule.setUiOtherContent {
            ProfileAddToGroupsContent(
                appState = state,
                target = RecipientSearch.Candidate(TARGET_HEX, "Alice", TARGET_NPROFILE),
                state =
                    ProfileGroupPickerState(
                        groups = listOf(groupItem("friends", "Friends"), groupItem("work", "Work")),
                        pendingGroupIds = emptySet(),
                        loadState = ProfileGroupPickerLoadState.READY,
                    ),
                busy = false,
                onClose = {},
                onRetry = {},
                onAdd = { submitted = it },
            )
        }
        composeRule.onNodeWithText("Friends").performClick()
        composeRule.onNodeWithText("Work").performClick()
        composeRule.onNodeWithTag("profile.add_groups.action").performClick()
        composeRule
            .onNodeWithContentDescription("Admin, Friends")
            .assertIsOff()
            .performClick()
            .assertIsOn()
        composeRule.onNodeWithContentDescription("Admin, Work").assertIsOff()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("profile.add_groups.action").performClick()
        composeRule.onNodeWithContentDescription("Admin, Friends").assertIsOn()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        // Deselecting and re-selecting Friends resets its Admin switch back to off.
        composeRule.onNodeWithText("Friends").performClick()
        composeRule.onNodeWithText("Friends").performClick()
        composeRule.onNodeWithTag("profile.add_groups.action").performClick()
        composeRule.onNodeWithContentDescription("Admin, Friends").assertIsOff()
        composeRule
            .onNodeWithContentDescription("Admin, Work")
            .assertIsOff()
            .performClick()
            .assertIsOn()
        composeRule.onNodeWithTag("selected_members_confirm").performClick()
        composeRule.runOnIdle {
            assertEquals(
                listOf(
                    ProfileGroupInviteTarget("friends", "Friends", makeAdmin = false),
                    ProfileGroupInviteTarget("work", "Work", makeAdmin = true),
                ),
                submitted,
            )
        }
    }

    /** Profile sheet confirm closes immediately, fires onReturnToChats, and invites with per-group Admin roles. */
    @Test fun profileConfirmClosesImmediatelyAndDispatchesAdminOnlyForToggledGroup() {
        val plainGroup = groupItem(ConversationTimelineTestIds.GROUP_ID, "Plain destination").group
        val adminGroup = groupItem("d".repeat(64), "Admin destination").group
        val releaseInvites = CountDownLatch(1)
        val fixture = BackgroundInviteRuntimeFixture(listOf(plainGroup, adminGroup), releaseInvites)
        val state = fixtureAppState(fixture)
        val chats = ChatsController(state, ACTIVE_ACCOUNT_REF) { _, _ -> emptyList() }
        var returnedToChats = 0
        try {
            attachEligibleGroups(state, chats, listOf(plainGroup, adminGroup))
            state.presentProfile(TARGET_NPROFILE, groupsInCommon = true)
            composeRule.setUiOtherContent {
                ProfileGroupForegroundCoordinator(
                    appState = state,
                    conversationController = null,
                    profileGroupForegroundState = ProfileGroupForegroundState(),
                    secureWindowEnabled = null,
                    profileSecurePolicy = SecureFlagPolicy.Inherit,
                    onOpenConversation = { _, _, _ -> },
                    onDismissProfile = state::clearPresentedProfile,
                    onClosePicker = {},
                    onReturnToChats = {
                        returnedToChats += 1
                        state.clearPresentedProfile()
                    },
                ) { Text("Chat list shell") }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(app.getString(R.string.person_add_to_group)).performClick()
            finishTransition()
            selectAndConfirmTwoGroups(plainGroup.name, adminGroup.name)
            assertEquals(1, returnedToChats)
            composeRule.onNodeWithTag(PROFILE_ADD_TO_GROUPS_CONTENT_TAG).assertDoesNotExist()
            composeRule.onNodeWithTag(PROFILE_SHEET_HOST_TAG).assertDoesNotExist()
            val activeSnapshot = state.profileGroupInvites.state.value
            assertFalse(activeSnapshot?.isTerminal == true)
            releaseAndAwaitFinished(releaseInvites, state, fixture)
            assertEquals(listOf(plainGroup.groupIdHex, adminGroup.groupIdHex), fixture.invited.toList())
            assertEquals(listOf(adminGroup.groupIdHex), fixture.initialAdminInvited.toList())
        } finally {
            releaseInvites.countDown()
            composeRule.runOnIdle {
                state.attachChatsController(null)
                chats.onCleared()
            }
        }
    }

    /** DM details Add to groups shares the same per-group Admin switch and leaves immediately to the chat list. */
    @Test fun dmDetailsAddToGroupsConfirmsWithAdminAndLeavesImmediately() {
        val plainGroup = groupItem(ConversationTimelineTestIds.GROUP_ID, "Plain destination").group
        val adminGroup = groupItem("d".repeat(64), "Admin destination").group
        val dmGroup =
            UiOtherFixtures.groupRecord("e".repeat(64), "nostr-dm").copy(
                name = "",
                admins = listOf(ACTIVE_ACCOUNT_HEX, TARGET_HEX),
                relays = listOf("wss://relay.example"),
            )
        val releaseInvites = CountDownLatch(1)
        val fixture = BackgroundInviteRuntimeFixture(listOf(plainGroup, adminGroup), releaseInvites, dmGroup = dmGroup)
        val state = fixtureAppState(fixture)
        val chats = ChatsController(state, ACTIVE_ACCOUNT_REF) { _, _ -> emptyList() }
        val controller = dmDetailsController(state, dmGroup)
        var returnedToChats = 0
        try {
            attachEligibleGroups(state, chats, listOf(plainGroup, adminGroup))
            composeRule.setUiOtherContent {
                GroupDetailsScreen(
                    appState = state,
                    controller = controller,
                    onBack = {},
                    onLeft = { error("Add to groups must return directly to Chats") },
                    onProfileGroupInvitesStarted = { returnedToChats += 1 },
                )
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
            composeRule.onNodeWithTag("chat_info.add_to_group").assertIsDisplayed().performClick()
            finishTransition()
            selectAndConfirmTwoGroups(plainGroup.name, adminGroup.name)
            assertEquals(1, returnedToChats)
            composeRule.onNodeWithTag(PROFILE_ADD_TO_GROUPS_CONTENT_TAG).assertDoesNotExist()
            val activeSnapshot = state.profileGroupInvites.state.value
            assertFalse(activeSnapshot?.isTerminal == true)
            releaseAndAwaitFinished(releaseInvites, state, fixture)
            assertEquals(listOf(plainGroup.groupIdHex, adminGroup.groupIdHex), fixture.invited.toList())
            assertEquals(listOf(adminGroup.groupIdHex), fixture.initialAdminInvited.toList())
        } finally {
            releaseInvites.countDown()
            composeRule.runOnIdle {
                controller.onCleared()
                state.attachChatsController(null)
                chats.onCleared()
            }
        }
    }

    /** Creates a verified two-member DM controller for [dmGroup] without hitting live native storage. */
    private fun dmDetailsController(
        state: WhiteNoiseAppState,
        dmGroup: AppGroupRecordFfi,
    ): ConversationController {
        val dmMembers = listOf(member(ACTIVE_ACCOUNT_HEX, true), member(TARGET_HEX, false))
        return ConversationController(
            appState = state,
            initialGroup = dmGroup,
            accountRefOverride = ACTIVE_ACCOUNT_REF,
            initialMemberSnapshot = GroupMemberSnapshot(dmMembers),
            groupRosterReader = { _, groupId ->
                GroupRosterFfi(
                    groupIdHex = groupId,
                    members =
                        dmMembers.map { entry ->
                            GroupMemberDetailsFfi(
                                memberIdHex = entry.memberIdHex,
                                account = entry.account,
                                local = entry.local,
                                isAdmin = true,
                                isSelf = entry.memberIdHex == ACTIVE_ACCOUNT_HEX,
                                npub = "npub-${entry.memberIdHex}",
                                displayName = if (entry.memberIdHex == TARGET_HEX) "Alice" else "Local profile",
                            )
                        },
                    epoch = 1uL,
                    rosterRevision = 1uL,
                    selfMembership = dmGroup.selfMembership,
                    memberCount = dmMembers.size.toUInt(),
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                )
            },
        )
    }

    /** Confirming while another invite run is active keeps the picker open and surfaces the wait notice. */
    @Test fun confirmingWhileAnotherRunIsActiveShowsNoticeAndKeepsPickerOpen() {
        val plainGroup = groupItem(ConversationTimelineTestIds.GROUP_ID, "Plain destination").group
        val releaseInvites = CountDownLatch(1)
        val fixture = BackgroundInviteRuntimeFixture(listOf(plainGroup), releaseInvites)
        val state = fixtureAppState(fixture)
        val chats = ChatsController(state, ACTIVE_ACCOUNT_REF) { _, _ -> emptyList() }
        val inFlight = CompletableDeferred<ProfileGroupInviteResult>()
        var returnedToChats = 0
        try {
            attachEligibleGroups(state, chats, listOf(plainGroup))
            state.profileGroupInvites.start(
                account = ACTIVE_ACCOUNT_REF,
                recipientName = "Existing person",
                targets = listOf(ProfileGroupInviteTarget("other", "Other group")),
                stillOwned = { true },
            ) { _, _ -> inFlight.await() }
            state.presentProfile(TARGET_NPROFILE, groupsInCommon = true)
            composeRule.setUiOtherContent {
                ProfileGroupForegroundCoordinator(
                    appState = state,
                    conversationController = null,
                    profileGroupForegroundState = ProfileGroupForegroundState(),
                    secureWindowEnabled = null,
                    profileSecurePolicy = SecureFlagPolicy.Inherit,
                    onOpenConversation = { _, _, _ -> },
                    onDismissProfile = state::clearPresentedProfile,
                    onClosePicker = {},
                    onReturnToChats = { returnedToChats += 1 },
                ) { Text("Chat list shell") }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(app.getString(R.string.person_add_to_group)).performClick()
            finishTransition()
            composeRule.onNodeWithText(plainGroup.name).performClick()
            composeRule.onNodeWithTag("profile.add_groups.action").performClick()
            composeRule.onNodeWithTag("selected_members_confirm").performClick()
            composeRule.waitForIdle()
            assertEquals(0, returnedToChats)
            composeRule.onNodeWithTag(PROFILE_ADD_TO_GROUPS_CONTENT_TAG).assertExists()
            composeRule
                .onNodeWithText(app.getString(R.string.profile_group_invite_already_running))
                .assertIsDisplayed()
            assertEquals(
                AppText.Resource(R.string.profile_group_invite_already_running),
                state.toast?.title,
            )
        } finally {
            inFlight.complete(ProfileGroupInviteResult.Cancelled)
            releaseInvites.countDown()
            composeRule.runOnIdle {
                state.attachChatsController(null)
                chats.onCleared()
            }
        }
    }

    /** Picks both destinations, toggles Admin only on [adminName], and taps Confirm. */
    private fun selectAndConfirmTwoGroups(
        plainName: String,
        adminName: String,
    ) {
        composeRule.onNodeWithText(plainName).performClick()
        composeRule.onNodeWithText(adminName).performClick()
        composeRule.onNodeWithTag("profile.add_groups.action").performClick()
        composeRule.onNodeWithContentDescription("Admin, $plainName").assertIsOff()
        composeRule.onNodeWithContentDescription("Admin, $adminName").assertIsOff().performClick()
        composeRule.onNodeWithTag("selected_members_confirm").performClick()
        composeRule.waitForIdle()
    }

    /** Releases the IO gate and waits for the background owner to finish without unexpected native calls. */
    private fun releaseAndAwaitFinished(
        releaseInvites: CountDownLatch,
        state: WhiteNoiseAppState,
        fixture: BackgroundInviteRuntimeFixture,
    ) {
        releaseInvites.countDown()
        composeRule.waitUntil(5_000) {
            assertEquals(emptyList<String>(), fixture.unexpected.toList())
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val snapshot = state.profileGroupInvites.state.value
            snapshot?.phase == ProfileGroupInvitePhase.Finished
        }
        assertEquals(emptyList<String>(), fixture.unexpected.toList())
    }

    /** Builds an isolated app state wired to [fixture] with no live chat-list window subscriptions. */
    private fun fixtureAppState(fixture: BackgroundInviteRuntimeFixture): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { ref -> if (ref == TARGET_NPROFILE) TARGET_HEX else null },
                accounts = listOf(activeAccount()),
                activeAccountRef = ACTIVE_ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime("profile-bg-test", fixture.runtime),
                profileReader = { null },
            )
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("No live window in test fixture") },
                openChats = { _, _ -> error("No live feed in test fixture") },
                presentedChatList = { _, _ -> emptyList() },
            )
        return state
    }

    /** Populates [chats] with eligible admin-owned groups that do not yet contain the invite target. */
    private fun attachEligibleGroups(
        state: WhiteNoiseAppState,
        chats: ChatsController,
        groups: List<AppGroupRecordFfi>,
    ) {
        state.attachChatsController(chats)
        chats.setChatListVisible(false)
        groups.forEach { group ->
            chats.applyChatListRow(
                chatRow(group.groupIdHex).copy(
                    title = group.name,
                    groupName = group.name,
                    conversationKind = ChatConversationKindFfi.GROUP,
                ),
            )
            chats.applyLocalGroupDetails(
                group,
                listOf(member(ACTIVE_ACCOUNT_HEX, true), member(THIRD_ACCOUNT_HEX, false)),
            )
        }
    }

    /** Advances Compose transition clocks and drains the main looper. */
    private fun finishTransition() {
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** Builds the running local-signing active account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACTIVE_ACCOUNT_REF, ACTIVE_ACCOUNT_HEX)

    /** Builds one admin-owned group row for picker fixtures. */
    private fun groupItem(
        groupIdHex: String,
        name: String,
    ) = ChatListItem(
        group =
            UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex").copy(
                name = name,
                admins = listOf(ACTIVE_ACCOUNT_HEX),
                relays = listOf("wss://relay.example"),
                encryptedMedia = UiOtherFixtures.encryptedMedia("https://blossom.primal.net"),
            ),
        latest = null,
        otherMemberAccount = null,
        memberCount = 2,
        memberSnapshot = null,
    )

    private companion object {
        val THIRD_ACCOUNT_HEX = "c".repeat(64)
        const val ACTIVE_ACCOUNT_REF = "active"
        const val ACTIVE_ACCOUNT_HEX = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val TARGET_HEX = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val TARGET_NPROFILE = "nprofile-test-alice"
    }
}

/** Records plain and initial-admin native invites while gating completion behind [releaseInvites]. */
private class BackgroundInviteRuntimeFixture(
    groups: List<AppGroupRecordFfi>,
    private val releaseInvites: CountDownLatch,
    private val dmGroup: AppGroupRecordFfi? = null,
) {
    private val groupsById = (groups + listOfNotNull(dmGroup)).associateBy { it.groupIdHex }
    val invited = CopyOnWriteArrayList<String>()
    val initialAdminInvited = CopyOnWriteArrayList<String>()
    val unexpected = CopyOnWriteArrayList<String>()
    private val selfRef = "active"
    private val selfHex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val targetHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val thirdHex = "c".repeat(64)
    private val npubs =
        mapOf(
            targetHex to "npub1424242424242424242424242424242424242424242424242424qamrcaj",
            selfHex to "npub1hwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwasxw04hu",
            thirdHex to "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz",
        )
    private val references =
        npubs.keys.associateWith { it } + npubs.entries.associate { it.value to it.key } +
            mapOf(selfRef to selfHex, "nprofile-test-alice" to targetHex)
    private val names = mapOf(selfHex to "Local profile", targetHex to "Alice", thirdHex to "Other member")
    val runtime =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, arguments ->
            val name = method.name.substringBefore('-')
            val args = fixtureArguments(name, method.parameterTypes, arguments.orEmpty().toList())
            when (name) {
                "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                "accountIdHex" -> readIdentity(name, args)
                "npub" -> npubs.getValue(readIdentity(name, args))
                "displayName" -> names.getValue(readIdentity(name, args))
                "isUserBlocked", "isFollowing" -> false
                "moderationReportingAvailable" -> false
                // The profile reads the target's kind-0 website (#5813); this fixture stores none.
                "userProfileWebsite" -> null
                "groupCommitDelivery" -> null
                "groupConversationSnapshot" -> snapshot(name, args)
                "inviteMembersDetailed" -> invite(name, args, withAdmins = false)
                "inviteMembersDetailedWithInitialAdmins" -> invite(name, args, withAdmins = true)
                "listSharedMedia",
                "listSharedMediaV2",
                "listGroupChats",
                "listChats",
                "timelineMessages",
                "backupHistoryAvailability",
                -> emptyList<Any>()
                "sharedMediaCounts",
                "groupDisappearingTimer",
                "accountDevicesActivation",
                "chatNotificationSettings",
                "groupMlsState",
                -> null
                "attachmentHistoryVersion" -> 0uL
                "subscribeEvents" -> Unit
                else -> reject("Unexpected native method $name")
            }
        } as MarmotInterface

    /** Strips the trailing Kotlin Continuation from suspend bridge arguments. */
    private fun fixtureArguments(
        name: String,
        parameterTypes: Array<Class<*>>,
        arguments: List<Any?>,
    ): List<Any?> {
        val semanticTypes =
            when (name) {
                "inviteMembersDetailed" -> listOf(String::class.java, String::class.java, List::class.java)
                "inviteMembersDetailedWithInitialAdmins" ->
                    listOf(String::class.java, String::class.java, List::class.java, List::class.java)
                "groupCommitDelivery", "groupConversationSnapshot" -> listOf(String::class.java, String::class.java)
                else -> return arguments
            }
        val expectedTypes = semanticTypes + Continuation::class.java
        if (parameterTypes.toList() != expectedTypes || arguments.lastOrNull() !is Continuation<*>) {
            reject("Unexpected suspend bridge for $name")
        }
        return arguments.dropLast(1)
    }

    /** Resolves a single identity argument to its account hex. */
    private fun readIdentity(
        name: String,
        args: List<Any?>,
    ): String {
        val ref = args.singleOrNull() as? String ?: reject("Unexpected $name arguments: $args")
        return references[ref] ?: reject("Unexpected identity $ref")
    }

    /** Looks up a destination group from `(accountRef, groupIdHex)`. */
    private fun groupFor(
        name: String,
        args: List<Any?>,
    ): AppGroupRecordFfi {
        if (args.size != 2 || args[0] != selfRef) reject("Unexpected $name arguments: $args")
        val id = args[1] as? String ?: reject("Unexpected $name group id: $args")
        return groupsById[id] ?: reject("Unexpected $name group id: $id")
    }

    /** Returns the updated group snapshot after recording any accepted invite. */
    private fun snapshot(
        name: String,
        args: List<Any?>,
    ): dev.ipf.marmotkit.GroupConversationSnapshotFfi {
        val group = groupFor(name, args)
        if (group.groupIdHex == dmGroup?.groupIdHex) {
            val result = mutation(group, listOf(selfHex, targetHex), listOf(selfHex, targetHex))
            return dev.ipf.marmotkit.GroupConversationSnapshotFfi(result.details, result.managementState)
        }
        val invitedHere = group.groupIdHex in invited
        val members = if (invitedHere) listOf(selfHex, targetHex, thirdHex) else listOf(selfHex, thirdHex)
        val admins = if (group.groupIdHex in initialAdminInvited) listOf(selfHex, targetHex) else listOf(selfHex)
        val result = mutation(group, members, admins)
        return dev.ipf.marmotkit.GroupConversationSnapshotFfi(result.details, result.managementState)
    }

    /** Blocks on [releaseInvites], validates plain vs initial-admin arguments, and records the invite. */
    private fun invite(
        name: String,
        args: List<Any?>,
        withAdmins: Boolean,
    ): dev.ipf.marmotkit.GroupInviteResultFfi {
        releaseInvites.await(5, TimeUnit.SECONDS)
        val group = groupFor(name, args.take(2))
        val expected =
            if (withAdmins) {
                listOf(selfRef, group.groupIdHex, listOf(targetHex), listOf(targetHex))
            } else {
                listOf(selfRef, group.groupIdHex, listOf(targetHex))
            }
        if (args != expected) reject("Unexpected $name arguments: $args")
        invited += group.groupIdHex
        if (withAdmins) initialAdminInvited += group.groupIdHex
        val admins = if (withAdmins) listOf(selfHex, targetHex) else listOf(selfHex)
        return mutation(group, listOf(selfHex, targetHex, thirdHex), admins).asTestInviteResult(listOf(targetHex))
    }

    /** Builds a mutation result for [group] with [members] and [admins]. */
    private fun mutation(
        group: AppGroupRecordFfi,
        members: List<String>,
        admins: List<String>,
    ) = testGroupMutationResult(members, admins, self = selfHex, selfRef = selfRef).let {
        it.copy(details = it.details.copy(group = group))
    }

    /** Records an unexpected native call and throws to fail the test immediately. */
    private fun reject(message: String): Nothing {
        unexpected += message
        error(message)
    }
}
