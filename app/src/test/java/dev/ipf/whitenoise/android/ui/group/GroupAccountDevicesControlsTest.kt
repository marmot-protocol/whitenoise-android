package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppExpiredInvitationFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.GroupLeaveFailureFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.InviteDeliveryFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.PendingWelcomeDeliveryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDevicesActivationReason
import dev.ipf.whitenoise.android.state.accountDevicesReadinessTestController
import dev.ipf.whitenoise.android.state.accountDevicesRefusalDetail
import dev.ipf.whitenoise.android.state.deviceUnlinkedAccount
import dev.ipf.whitenoise.android.state.failureDetail
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.state.wipeReport
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.medialibrary.GroupAttachmentFixture
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/**
 * A group offers linked-device membership only when MDK says it is eligible, an unlinked device is reported as
 * that, and a sign-out handed to the account's other devices is not counted as finished.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class GroupAccountDevicesControlsTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Group Info may still show the predecessor while native readiness already describes its successor. */
    @Test fun anOpenGroupOverviewHidesLinkedDeviceStatusWhenTheGroupIsReinitialized() {
        val account = "alice"
        val self = ConversationTimelineTestIds.ACCOUNT_ID
        var snapshot = groupConversationSnapshotFixture("Weekend hikers", admin = false)
        val group = snapshot.details.group
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { self },
                accounts = listOf(UiOtherFixtures.account(account, self)),
                activeAccountRef = account,
                profileReader = { null },
                initialMarmotRuntime = overviewRuntime(self) { snapshot.details.mlsState },
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val localMember = AppGroupMemberRecordFfi(memberIdHex = self, account = account, local = true)
        val members = GroupMemberSnapshot(listOf(localMember))
        val controller =
            ConversationController(
                state,
                group,
                members,
                initialIsDm = false,
                groupSnapshotReader = { _, _ -> snapshot },
            )
        val label = context.getString(R.string.group_account_devices_enabled)
        compose.setUiOtherContent {
            GroupDetailsScreen(state, controller, onBack = {}, onLeft = {})
        }
        compose.onNodeWithText(label).assertExists()

        compose.runOnIdle {
            val predecessor = group.copy(reinitialized = true, successorGroupIdHex = "cd".repeat(32))
            val lifecycle = GroupLifecycleStateFfi.REINITIALIZED
            snapshot =
                snapshot.copy(
                    details =
                        snapshot.details.copy(
                            group = predecessor,
                            mlsState = snapshot.details.mlsState.copy(lifecycleState = lifecycle),
                        ),
                    managementState = snapshot.managementState.copy(lifecycleState = lifecycle),
                )
            controller.applyGroupStateForTest(predecessor)
            controller.accountDevicesGroupRevision++
            assertTrue(controller.isSelfMember)
        }

        compose.onNodeWithTag("chat_info.list").assertExists()
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    /** Only MDK's Eligible answer offers the action, which asks for confirmation rather than acting at once. */
    @Test fun onlyAnEligibleGroupOffersTheAction() {
        var requests = 0
        rows(AccountDevicesActivationFfi.ELIGIBLE, onEnableRequested = { requests++ })
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).assertDoesNotExist()
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    /** A newer group revision immediately retires the old action while its new eligibility read is suspended. */
    @Test fun aRemoteChangeRetiresEligibilityBeforeTheNewAnswerReturns() {
        val refreshed = CompletableDeferred<AccountDevicesReadinessFfi>()
        val replies = mutableListOf(CompletableDeferred(readiness(AccountDevicesActivationFfi.ELIGIBLE)), refreshed)
        withReadinessController({ replies.removeAt(0).await() }) { controller ->
            compose.setUiOtherContent {
                val readiness = observeGroupAccountDevicesReadiness(controller) {}
                SettingsGroup { groupAccountDevicesRows(readiness, enabled = true, onEnableRequested = {}) }
            }
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertExists()
            compose.runOnIdle { controller.accountDevicesGroupRevision++ }
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
            compose.runOnIdle { refreshed.complete(readiness(AccountDevicesActivationFfi.ALREADY_ENABLED)) }
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).assertExists()
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
        }
    }

    /**
     * An admin's warning stays through a refresh of the same group, through closing and reopening the screen while that
     * refresh is held, and changes when it answers. Losing the role removes it, and the admin answer still on its way
     * never brings it back.
     */
    @Test fun aMemberWarningOutlivesARefreshButNotTheAdminRole() {
        val replies = List(3) { CompletableDeferred<AccountDevicesReadinessFfi>() }
        var calls = 0
        val open = mutableStateOf(true)
        withReadinessController({ replies.getOrNull(calls++)?.await() ?: blocked(null) }) { controller ->
            compose.setUiOtherContent {
                if (open.value) {
                    observeGroupAccountDevicesReadiness(controller) {}
                    val block = rememberGroupMemberDeviceStatus(controller, isDm = false).blockerFor(PEER)
                    block?.let { GroupMemberDeviceWarning("Bob", it) }
                }
            }
            compose.runOnIdle { replies[0].complete(blocked(AccountDevicesBlockFfi.NEEDS_UPDATE)) }
            warning(R.string.group_linked_devices_block_update).assertExists()

            compose.runOnIdle { controller.accountDevicesGroupRevision++ }
            compose.runOnIdle { assertNull(controller.accountDevices.currentReadiness) }
            warning(R.string.group_linked_devices_block_update).assertExists()
            compose.runOnIdle { open.value = false }
            warning(R.string.group_linked_devices_block_update).assertDoesNotExist()
            compose.runOnIdle { open.value = true }
            warning(R.string.group_linked_devices_block_update).assertExists()
            compose.runOnIdle { assertEquals(2, calls) }
            compose.runOnIdle { replies[1].complete(blocked(AccountDevicesBlockFfi.NEEDS_REPLACEMENT)) }
            warning(R.string.group_linked_devices_block_rejoin).assertExists()

            compose.runOnIdle { controller.accountDevicesGroupRevision++ }
            compose.runOnIdle { controller.group = controller.group.copy(admins = emptyList()) }
            warning(R.string.group_linked_devices_block_rejoin).assertDoesNotExist()
            compose.runOnIdle { replies[2].complete(blocked(AccountDevicesBlockFfi.NEEDS_UPDATE)) }
            warning(R.string.group_linked_devices_block_update).assertDoesNotExist()
        }
    }

    /** A member who is not an admin, and a group whose answer is unread, show no row. */
    @Test fun aNonAdminAndAnUnreadAnswerShowNothing() {
        rows(AccountDevicesActivationFfi.NOT_ADMIN)
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).assertDoesNotExist()
    }

    /** No row is shown before MDK has answered. */
    @Test fun anUnreadAnswerShowsNothing() {
        rows(null)
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).assertDoesNotExist()
    }

    /** A group that already has it says so and offers nothing, because it cannot be turned off. */
    @Test fun anEnabledGroupSaysSoAndOffersNothing() {
        rows(AccountDevicesActivationFfi.ALREADY_ENABLED)
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
        val enabled = context.getString(R.string.group_account_devices_enabled)
        compose.onNodeWithText(enabled, substring = true).assertExists()
    }

    /** A group that cannot take it yet gives MDK's reason and offers nothing. */
    @Test fun anIneligibleGroupGivesItsReason() {
        rows(AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE)
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
        val reason = context.getString(R.string.group_account_devices_members_need_update)
        compose.onNodeWithText(reason, substring = true).assertExists()
    }

    /** Other members' blocker identities disappear as soon as admin access is removed. */
    @Test fun memberBlockersRequireCurrentAdminAccess() {
        val blocker = AccountDevicesBlockerFfi("AA", AccountDevicesBlockFfi.NEEDS_UPDATE)
        val readiness =
            AccountDevicesReadinessFfi(AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE, null, listOf(blocker))
        assertEquals(mapOf("aa" to AccountDevicesBlockFfi.NEEDS_UPDATE), groupAccountDeviceBlockers(readiness, true))
        assertTrue(groupAccountDeviceBlockers(readiness, false).isEmpty())
    }

    /** A member can see their own readiness blocker even when they cannot turn linked devices on. */
    @Test fun aMemberSeesTheirOwnDeviceBlocker() {
        compose.setUiOtherContent {
            SettingsGroup {
                val readiness =
                    AccountDevicesReadinessFfi(
                        AccountDevicesActivationFfi.NOT_ADMIN,
                        AccountDevicesBlockFfi.NEEDS_REPLACEMENT,
                        emptyList(),
                    )
                groupAccountDevicesRows(readiness, enabled = true, onEnableRequested = {})
            }
        }
        compose.onNodeWithText(context.getString(R.string.group_linked_devices_block_rejoin)).assertExists()
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
    }

    /**
     * A device can be up to date while its chat still waits, so the chat's status and the account row say to update
     * only if needed and to open the chat (#5733).
     */
    @Test fun anUpdateBlockerSaysToOpenTheChat() {
        val block = AccountDevicesBlockFfi.NEEDS_UPDATE
        val readiness = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE, block, emptyList())
        compose.setUiOtherContent {
            SettingsGroup { groupAccountDevicesRows(readiness, enabled = true, onEnableRequested = {}) }
        }
        compose.onNodeWithText("Someone in this chat may need to update White Noise and open this chat.").assertExists()
        compose.onNodeWithText(context.getString(R.string.group_linked_devices_block_update)).assertExists()
        assertTrue(context.getString(R.string.group_linked_devices_block_update).contains("open this chat"))
    }

    /** Each reason MDK can give for an ineligible group has its own sentence, and the other answers have none. */
    @Test fun eachIneligibleReasonHasItsOwnSentence() {
        val without =
            listOf(
                AccountDevicesActivationFfi.ELIGIBLE,
                AccountDevicesActivationFfi.NOT_ADMIN,
                AccountDevicesActivationFfi.ALREADY_ENABLED,
            )
        val reasons = (AccountDevicesActivationFfi.entries - without.toSet()).map(::accountDevicesActivationReason)
        without.forEach { assertNull(it.toString(), accountDevicesActivationReason(it)) }
        assertFalse(reasons.any { it == null })
        assertEquals(reasons.size, reasons.toSet().size)
    }

    /** A refusal at commit time reports MDK's reason; any other failure keeps the generic retry copy. */
    @Test fun aRefusalAtCommitReportsMdksReason() {
        val reason = AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED
        val refused = MarmotKitException.AccountDevicesActivationRefused("group", reason)
        assertEquals(AppText.Resource(R.string.group_account_devices_limit), accountDevicesRefusalDetail(refused))
        assertEquals(
            AppText.Resource(R.string.error_try_again),
            accountDevicesRefusalDetail(MarmotKitException.TransportClosed()),
        )
    }

    /** The confirmation says the change cannot be undone, and cancelling it changes nothing. */
    @Test fun theConfirmationSaysItCannotBeUndone() {
        var confirms = 0
        var dismissals = 0
        compose.setUiOtherContent {
            GroupAccountDevicesConfirmDialog(onConfirm = { confirms++ }, onDismiss = { dismissals++ })
        }
        compose.onNodeWithText(context.getString(R.string.group_account_devices_confirm_message)).assertExists()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0 to 1, confirms to dismissals) }
    }

    /** Only the confirm button turns linked devices on for the chat. */
    @Test fun onlyTheConfirmButtonProceeds() {
        var confirms = 0
        compose.setContent {
            WhiteNoiseTheme { GroupAccountDevicesConfirmDialog(onConfirm = { confirms++ }, onDismiss = {}) }
        }
        compose.onNodeWithText(context.getString(R.string.group_account_devices_confirm)).performClick()
        compose.runOnIdle { assertEquals(1, confirms) }
    }

    @Test fun onlyTheUnlinkEventNamesAnUnlinkedProfile() {
        assertEquals("work", deviceUnlinkedAccount(MarmotEventFfi.DeviceUnlinked("id", "work")))
        assertNull(deviceUnlinkedAccount(MarmotEventFfi.LinkedDevicesChanged("id", "work")))
        assertNull(deviceUnlinkedAccount(MarmotEventFfi.DeviceLinkChanged("id", "work")))
    }

    /** Signing in to an unlinked account explains the unlink instead of suggesting a retry. */
    @Test fun signingInToAnUnlinkedAccountExplainsTheUnlink() {
        val unlinked = MarmotKitException.AccountUnlinked("work")
        val detail = failureDetail(unlinked, AppText.Resource(R.string.error_try_again))
        assertEquals(AppText.Resource(R.string.error_account_unlinked), detail)
    }

    /** Chats handed to the account's other devices are reported apart from the chats this device left. */
    @Test fun chatsHandedToOtherDevicesAreNotCountedAsLeft() {
        val report = wipeReport(outcome(groupsLeft = 2u, groupsLeftToSiblings = 5u))
        assertEquals(2, report.stages.first().completedCount)
        assertEquals(5, report.chatsLeftToOtherDevices)
        assertTrue(report.clean)
    }

    /** A sign-out that could not reach the other devices is not clean, even with no failed chat. */
    @Test fun aSignOutThatCouldNotReachTheOtherDevicesIsNotClean() {
        val report = wipeReport(outcome(siblingsNotReached = true))
        assertTrue(report.otherDevicesNotReached)
        assertFalse(report.clean)
        assertEquals(1, report.issueCount)
    }

    /** Failed chats and an unreached handoff are counted together. */
    @Test fun failuresAndAnUnreachedHandoffAddUp() {
        val failure = GroupLeaveFailureFfi("a".repeat(64), "not removed")
        val report = wipeReport(outcome(siblingsNotReached = true, failures = listOf(failure)))
        assertEquals(2, report.issueCount)
    }

    /**
     * An admin's status names the accounts it waits on after MDK's reason: three names, then how many others,
     * without the admin's own account, whose own row explains it. Only the names shown are looked up (#4389).
     */
    @Test
    fun anAdminSeesWhomLinkedDevicesWaitFor() {
        val requested = mutableListOf<String>()
        val names = mapOf("b1" to "Bob", "c2" to "Carol", "d3" to "Dave", "e4" to "Erin", "f5" to "Frank")
        val waiting = AccountDevicesWaitingNames(true, "AA", { names.getValue(it) }, { requested += it })
        namedRows(listOf("aa", "b1", "c2", "d3", "e4", "f5").map { it to AccountDevicesBlockFfi.NEEDS_UPDATE }, waiting)

        val reason = context.getString(R.string.group_account_devices_members_need_update)
        compose.onNodeWithText("$reason Waiting for Bob, Carol, Dave, and 2 others.").assertExists()
        compose.runOnIdle { assertEquals(listOf("b1", "c2", "d3"), requested) }
    }

    /**
     * Only members blocked for the reason the status gives are named next to it. With the admin's own device needing
     * an update and Carol's needing to rejoin, Carol is not named under the update reason, which is not hers (#4389).
     */
    @Test
    fun aMemberIsNamedOnlyUnderTheirOwnReason() {
        val names = mapOf("b1" to "Bob", "c2" to "Carol")
        val waiting = AccountDevicesWaitingNames(true, "aa", { names.getValue(it) }, {})
        val blockers =
            listOf(
                "aa" to AccountDevicesBlockFfi.NEEDS_UPDATE,
                "c2" to AccountDevicesBlockFfi.NEEDS_REPLACEMENT,
                "b1" to AccountDevicesBlockFfi.NEEDS_UPDATE,
            )
        namedRows(blockers, waiting)

        val reason = context.getString(R.string.group_account_devices_members_need_update)
        compose.onNodeWithText("$reason Waiting for Bob.").assertExists()
        compose.onNodeWithText("Carol", substring = true).assertDoesNotExist()
    }

    /** A member who is not an admin gets MDK's reason alone, never whom the group waits on. */
    @Test
    fun aMemberWhoIsNotAnAdminIsNotToldWhom() {
        val waiting = AccountDevicesWaitingNames(false, "aa", { "Bob" }, { error("nothing to look up") })
        namedRows(listOf("b1" to AccountDevicesBlockFfi.NEEDS_UPDATE), waiting)

        val reason = context.getString(R.string.group_account_devices_members_need_update)
        compose.onNodeWithText(reason).assertExists()
        compose.onNodeWithText("Waiting for", substring = true).assertDoesNotExist()
    }

    private fun readiness(
        activation: AccountDevicesActivationFfi,
        blockers: List<AccountDevicesBlockerFfi> = emptyList(),
    ) = AccountDevicesReadinessFfi(activation, null, blockers)

    /** An answer that names [PEER] with [block], or nobody. */
    private fun blocked(block: AccountDevicesBlockFfi?) =
        readiness(
            AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
            listOfNotNull(block?.let { AccountDevicesBlockerFfi(PEER, it) }),
        )

    private fun warning(reasonRes: Int) = compose.onNodeWithContentDescription("Bob: ${context.getString(reasonRes)}")

    /** Runs [exercise] on a real controller whose native reads are scripted by [read], then retires it. */
    private fun withReadinessController(
        read: suspend () -> AccountDevicesReadinessFfi,
        exercise: (ConversationController) -> Unit,
    ) {
        val controller = accountDevicesReadinessTestController(Dispatchers.Unconfined, read)
        try {
            exercise(controller)
        } finally {
            compose.runOnIdle { controller.onCleared() }
        }
    }

    /** Group Info rows for a group whose members need an update, with MDK's [blockers], named through [waiting]. */
    private fun namedRows(
        blockers: List<Pair<String, AccountDevicesBlockFfi>>,
        waiting: AccountDevicesWaitingNames,
    ) {
        val readiness =
            AccountDevicesReadinessFfi(
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                null,
                blockers.map { (id, block) -> AccountDevicesBlockerFfi(id, block) },
            )
        compose.setContent {
            WhiteNoiseTheme {
                SettingsGroup { groupAccountDevicesRows(readiness, waiting, enabled = true) {} }
            }
        }
    }

    /** Renders the linked-devices rows of a group for [activation]. */
    private fun rows(
        activation: AccountDevicesActivationFfi?,
        onEnableRequested: () -> Unit = {},
    ) {
        compose.setUiOtherContent {
            SettingsGroup {
                val readiness = activation?.let { AccountDevicesReadinessFfi(it, null, emptyList()) }
                groupAccountDevicesRows(readiness, enabled = true, onEnableRequested = onEnableRequested)
            }
        }
    }

    /** A wipe outcome with the given leave and handoff results and a completed local cleanup. */
    private fun outcome(
        groupsLeft: UInt = 0u,
        groupsLeftToSiblings: UInt = 0u,
        siblingsNotReached: Boolean = false,
        failures: List<GroupLeaveFailureFfi> = emptyList(),
    ) = WipeOutcomeFfi(
        groupsLeft = groupsLeft,
        groupLeaveFailures = failures,
        keyPackagesDeleted = 1u,
        keyPackageFailures = emptyList(),
        localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
        groupsLeftToSiblings = groupsLeftToSiblings,
        siblingsNotReached = siblingsNotReached,
    )

    private companion object {
        val PEER = "b".repeat(64)
    }
}

/** Answers what an open Group Info asks for. Linked devices are on unless [readiness] says otherwise. */
internal fun overviewRuntime(
    self: String,
    readiness: suspend () -> AccountDevicesReadinessFfi = {
        AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ALREADY_ENABLED, null, emptyList())
    },
    readMlsState: suspend () -> AppGroupMlsStateFfi,
): AppMarmotRuntime {
    val api = MarmotInterface::class.java
    val native =
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "linked-device-overview-test"
                "accountDevicesActivation" -> {
                    @Suppress("UNCHECKED_CAST")
                    val continuation = checkNotNull(args).last() as Continuation<AccountDevicesReadinessFfi>
                    readiness.startCoroutineUninterceptedOrReturn(continuation)
                }
                "expiredInvitations" -> emptyList<AppExpiredInvitationFfi>()
                "groupMlsState" -> {
                    @Suppress("UNCHECKED_CAST")
                    val continuation = checkNotNull(args).last() as Continuation<AppGroupMlsStateFfi>
                    readMlsState.startCoroutineUninterceptedOrReturn(continuation)
                }
                "groupPendingCommit" -> null
                "inviteDeliveries" -> emptyList<InviteDeliveryFfi>()
                "invitePlans" -> emptyList<AppInvitePlanFfi>()
                "pendingWelcomeDeliveries" -> emptyList<PendingWelcomeDeliveryFfi>()
                "timelineMessages" ->
                    TimelinePageFfi(
                        messages = emptyList(),
                        hasMoreBefore = false,
                        hasMoreAfter = false,
                    )
                else -> error("Unexpected Group Info native call: $name")
            }
        } as MarmotInterface
    val attachments = GroupAttachmentFixture(emptyList())
    val runtime =
        object : MarmotInterface by native {
            /** Supplies the default notification settings for the mounted chat. */
            override fun chatNotificationSettings(
                accountRef: String,
                groupIdHex: String,
            ): ChatNotificationSettingsFfi =
                ChatNotificationSettingsFfi(
                    accountRef,
                    self,
                    groupIdHex,
                    false,
                    null,
                    0L,
                    ChatNotificationModeFfi.ALL,
                )

            /** Keeps the mounted observer open until its scope closes. */
            override fun subscribeEvents(): EventsSubscription = nativeHandleStub(IdleOverviewEvents::class.java)

            /** Provides the empty, versioned media history used by Group Info. */
            override suspend fun attachmentHistoryPage(
                accountRef: String,
                groupIdHex: String,
                limit: UInt,
                cursor: AttachmentHistoryCursor?,
            ): AttachmentPageReadFfi = attachments.page(cursor)

            /** Uses the same version as the page so the mounted reader can reconcile them. */
            override suspend fun attachmentHistoryVersion(
                accountRef: String,
                groupIdHex: String,
            ): AttachmentHistoryVersion = attachments.version()
        }
    return AppMarmotRuntime("linked-device-overview-test", runtime)
}

/** Stays open until the lifecycle observer is cancelled, with no native handle to release. */
private class IdleOverviewEvents : EventsSubscription(NoPointer) {
    override suspend fun next(): MarmotEventFfi? = awaitCancellation()

    override fun destroy() = Unit

    override fun close() = Unit
}
