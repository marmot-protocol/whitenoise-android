package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDevicesReadinessTestController
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.state.refreshManagementState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.ConversationWindowVisibleEffect
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Group Info opens with what the chat already knows, and nothing on it moves when a fresh answer arrives (#6403). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class GroupDetailsFirstFrameTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val enabled = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ALREADY_ENABLED, null, emptyList())

    /** The linked-devices line comes from the answer read while the chat was open, not from this visit's read. */
    @Test fun linkedDevicesLineShowsWhileThisVisitsReadIsStillRunning() {
        var reads = 0
        val controller = overviewController { if (++reads == 1) enabled else awaitCancellation() }
        compose.runOnIdle { controller.accountDevices.readAhead() }
        compose.waitUntil { controller.accountDevices.lastAnswer != null }
        // A change since that read means the page asks again and must not act on the remembered answer.
        compose.runOnIdle { controller.accountDevicesGroupRevision++ }

        compose.setUiOtherContent {
            GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
        }
        compose.waitUntil { reads == 2 }

        compose.onNodeWithText(context.getString(R.string.group_account_devices_enabled)).assertExists()
        assertNull(controller.accountDevices.currentReadiness)
    }

    /**
     * An eligible answer read ahead shows the row at once even though the group has not changed, but turning on
     * linked devices cannot be undone, so it waits for the read this visit started.
     */
    @Test fun aReadAheadAnswerShowsTheActionButCannotTurnItOn() {
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        val fresh = CompletableDeferred<AccountDevicesReadinessFfi>()
        var reads = 0
        val controller = overviewController(admin = true) { if (++reads == 1) eligible else fresh.await() }
        // An open chat already holds its roster and policies, so opening Group Info changes neither.
        runBlocking { controller.refreshManagementState() }
        controller.accountDevices.readAhead()
        compose.waitUntil { controller.accountDevices.lastAnswer != null }

        compose.setUiOtherContent {
            GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
        }
        compose.waitUntil { reads == 2 }
        compose.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()

        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(eligible, controller.accountDevices.currentReadiness) }

        compose.runOnIdle { fresh.complete(eligible) }
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertIsEnabled()
    }

    /** A read-ahead still running when Group Info opens fills the row, but only this visit's read enables it. */
    @Test fun aReadAheadStillRunningWhenTheVisitOpensCannotTurnItOn() {
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        val earlier = CompletableDeferred<AccountDevicesReadinessFfi>()
        val fresh = CompletableDeferred<AccountDevicesReadinessFfi>()
        var reads = 0
        val controller = overviewController(admin = true) { if (++reads == 1) earlier.await() else fresh.await() }
        runBlocking { controller.refreshManagementState() }
        controller.accountDevices.readAhead()
        compose.waitUntil { reads == 1 }

        compose.setUiOtherContent {
            GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
        }
        compose.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        compose.runOnIdle { earlier.complete(eligible) }
        compose.waitUntil { reads == 2 }

        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(eligible, controller.accountDevices.currentReadiness) }

        compose.runOnIdle { fresh.complete(eligible) }
        compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertIsEnabled()
    }

    /** A visit eventually serves a fresh answer even if the speculative request never completes. */
    @Test fun aStalledReadAheadCannotStrandThisVisitsRead() {
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        var reads = 0
        val controller = overviewController(admin = true) { if (++reads == 1) awaitCancellation() else eligible }
        runBlocking { controller.refreshManagementState() }
        controller.accountDevices.readAhead()
        compose.waitUntil { reads == 1 }

        try {
            compose.setUiOtherContent {
                GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
            }
            compose.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            compose.waitUntil { controller.accountDevices.confirmedForVisit }

            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).performScrollTo().assertIsEnabled()
            assertEquals(2, reads)
        } finally {
            compose.runOnIdle { controller.onCleared() }
        }
    }

    /** A cached blocker stays visible after this visit fails, and only a fresh answer can enable the action. */
    @Test fun aFailedFreshReadCanBeRetriedWithACachedBlocker() {
        val blocked = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE, null, emptyList())
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        val retried = CompletableDeferred<AccountDevicesReadinessFfi>()
        var reads = 0
        val controller =
            overviewController(admin = true) {
                when (++reads) {
                    1 -> blocked
                    2 -> error("readiness read failed")
                    else -> retried.await()
                }
            }
        runBlocking { controller.refreshManagementState() }
        controller.accountDevices.readAhead()
        compose.waitUntil { controller.accountDevices.lastAnswer != null }
        compose.runOnIdle {
            controller.accountDevicesGroupRevision++
            assertNull(controller.accountDevices.currentReadiness)
        }
        compose.setUiOtherContent {
            GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
        }
        try {
            compose.waitUntil { controller.accountDevices.freshReadFailed }
            compose.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            val confirmTitle = context.getString(R.string.group_account_devices_confirm_title)

            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).performScrollTo().assertExists()
            compose
                .onNodeWithTag(GROUP_ACCOUNT_DEVICES_RETRY_TAG)
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
            compose.waitUntil { reads == 3 }
            compose.onNodeWithText(confirmTitle).assertDoesNotExist()
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_RETRY_TAG).assertDoesNotExist()
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG).assertExists()

            compose.runOnIdle { retried.complete(eligible) }
            compose
                .onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG)
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
            compose.onNodeWithText(confirmTitle).assertExists()
        } finally {
            compose.runOnIdle { controller.onCleared() }
        }
    }

    /** The first visible read can fail before the eligible action exists. */
    @Test fun aColdReadFailureOffersRetryBeforeAnyActivation() {
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        val retried = CompletableDeferred<AccountDevicesReadinessFfi>()
        var reads = 0
        val controller =
            overviewController(admin = true) {
                if (++reads == 1) error("first readiness read failed")
                retried.await()
            }
        runBlocking { controller.refreshManagementState() }
        try {
            compose.setUiOtherContent {
                GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
            }
            compose.waitUntil { controller.accountDevices.freshReadFailed }
            compose.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            val confirmTitle = context.getString(R.string.group_account_devices_confirm_title)
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
            compose
                .onNodeWithTag(GROUP_ACCOUNT_DEVICES_RETRY_TAG)
                .performScrollTo()
                .assertIsEnabled()
                .performClick()

            compose.waitUntil { reads == 2 }
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_RETRY_TAG).assertDoesNotExist()
            compose.onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG).assertDoesNotExist()
            compose.onNodeWithText(confirmTitle).assertDoesNotExist()

            compose.runOnIdle { retried.complete(eligible) }
            compose
                .onNodeWithTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG)
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
            compose.onNodeWithText(confirmTitle).assertExists()
        } finally {
            compose.runOnIdle { controller.onCleared() }
        }
    }

    /** Before MDK answers, only the height of the encryption line is there: no text, tag or description. */
    @Test fun encryptionLineKeepsItsPlaceAndClaimsNothingUntilItIsRead() {
        val controller = overviewController { enabled }
        var status by mutableStateOf<ChatEncryptionStatus?>(null)
        var loading by mutableStateOf(true)
        compose.setUiOtherContent {
            Column(Modifier.testTag("slot")) { ChatEncryptionFooterSlot(status, controller, loading = loading) }
        }
        val title = context.getString(R.string.chat_encryption_quantum_safe_title)
        val reserved = slotHeight()
        assertTrue(reserved > 0)
        // The merged tree is what TalkBack reads and UI Automator finds.
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertDoesNotExist()

        compose.runOnIdle {
            status = ChatEncryptionStatus.QUANTUM_SAFE
            loading = false
        }

        compose.onNodeWithText(title).assertExists()
        assertEquals(reserved, slotHeight())
    }

    /** Once an eligible chat's MLS read settles as classical or unavailable, the reserved footer gap drops. */
    @Test fun settledNonQuantumSafeChatDropsReservedEncryptionSlot() {
        val controller = overviewController { enabled }
        val gate = CompletableDeferred<dev.ipf.marmotkit.AppGroupMlsStateFfi?>()
        compose.setUiOtherContent {
            val encryption = rememberChatEncryptionStatus(controller.appState, controller) { gate.await() }
            Column(Modifier.testTag("slot")) {
                ChatEncryptionFooterSlot(encryption.status, controller, loading = encryption.loading)
            }
        }
        assertTrue(slotHeight() > 0)

        compose.runOnIdle {
            gate.complete(
                dev.ipf.whitenoise.android.state
                    .groupConversationSnapshotFixture("Design", admin = true)
                    .details
                    .mlsState
                    .copy(encryptionStatus = dev.ipf.marmotkit.GroupEncryptionStatusFfi.CLASSICAL),
            )
        }
        compose.waitUntil { slotHeight() == 0 }
        assertEquals(0, slotHeight())
    }

    /** Resolving a classical chat does not shift the bottom controls while the user is there. */
    @Test fun aClassicalAnswerKeepsTheBottomControlsAnchored() {
        val readStarted = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<AppGroupMlsStateFfi>()
        val controller =
            overviewController(readMlsState = {
                readStarted.complete(Unit)
                answer.await()
            }) { enabled }
        compose.setUiOtherContent {
            Box(Modifier.height(420.dp)) {
                GroupDetailsScreen(controller.appState, controller, onBack = {}, onLeft = {})
            }
        }
        compose.waitUntil { readStarted.isCompleted }
        val list = compose.onNodeWithTag("chat_info.list")
        val scroll = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val pendingMax = scroll.maxValue()
        assertTrue(pendingMax > 0f)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, pendingMax) }
        compose.waitForIdle()
        val leave = compose.onNodeWithText(context.getString(R.string.leave_group))
        val bottomControlTop = leave.fetchSemanticsNode().boundsInRoot.top
        assertEquals(pendingMax, scroll.value(), 0f)

        val classical =
            groupConversationSnapshotFixture("Weekend hikers", admin = false)
                .details.mlsState
                .copy(encryptionStatus = GroupEncryptionStatusFfi.CLASSICAL)
        compose.runOnIdle { answer.complete(classical) }
        compose.waitForIdle()
        assertEquals(pendingMax, scroll.value(), 0f)
        assertEquals(bottomControlTop, leave.fetchSemanticsNode().boundsInRoot.top, 0f)
        compose.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertDoesNotExist()

        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -pendingMax) }
        compose.waitUntil { scroll.maxValue() < pendingMax }
        assertTrue(scroll.value() < pendingMax)
        compose.runOnIdle { controller.onCleared() }
    }

    /** Cancelling a pending leave keeps only the line's place until a fresh read answers, even one that fails. */
    @Test fun cancellingAPendingLeaveNeverShowsTheEarlierEncryptionAnswer() {
        val controller = overviewController { enabled }
        val quantumSafe =
            groupConversationSnapshotFixture("Weekend hikers", admin = false)
                .details
                .mlsState
                .copy(encryptionStatus = dev.ipf.marmotkit.GroupEncryptionStatusFfi.POST_QUANTUM)
        val second = CompletableDeferred<dev.ipf.marmotkit.AppGroupMlsStateFfi?>()
        var reads = 0
        compose.setUiOtherContent {
            val encryption =
                rememberChatEncryptionStatus(controller.appState, controller) {
                    if (++reads == 1) quantumSafe else second.await()
                }
            Column(Modifier.testTag("slot")) {
                ChatEncryptionFooterSlot(encryption.status, controller, loading = encryption.loading)
            }
        }
        val title = context.getString(R.string.chat_encryption_quantum_safe_title)
        compose.onNodeWithText(title).assertExists()
        val reserved = slotHeight()

        compose.runOnIdle { controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = true)) }
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle { controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = false)) }
        compose.waitForIdle()
        compose.waitUntil { reads == 2 }

        compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertDoesNotExist()
        assertEquals(reserved, slotHeight())

        compose.runOnIdle { second.complete(null) }
        compose.waitUntil { slotHeight() == 0 }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    /** A chat that can never show the line reserves nothing for it. */
    @Test fun aLeavingChatReservesNoEncryptionLine() {
        val controller = overviewController { enabled }
        controller.applyGroupStateForTest(controller.group.copy(leaveRequestPending = true))
        compose.setUiOtherContent {
            Column(Modifier.testTag("slot")) { ChatEncryptionFooterSlot(null, controller, loading = true) }
        }
        assertEquals(0, slotHeight())
    }

    /** Opening a chat reads ahead once it is on screen, and new messages do not read again. */
    @Test fun anOpenChatReadsAheadOnceHoweverManyMessagesArrive() {
        var reads = 0
        val controller =
            accountDevicesReadinessTestController(Dispatchers.Unconfined) {
                reads++
                enabled
            }
        var revealed by mutableStateOf(false)
        var newest by mutableStateOf("first")
        controller.membersVerified = true
        controller.markAuthoritativeTimelinePublishedForTest()
        compose.setUiOtherContent {
            ConversationWindowVisibleEffect(
                controller = controller,
                transcriptReadyToReveal = revealed,
                routeTransitionInProgress = false,
                transcriptRoutedAway = false,
                newestPresentationId = newest,
            )
        }
        compose.waitForIdle()
        assertEquals(0, reads)

        compose.runOnIdle { revealed = true }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitUntil(5_000) {
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper()
            reads == 1
        }
        repeat(3) { index ->
            compose.runOnIdle {
                newest = "message $index"
                controller.accountDevicesGroupRevision++
            }
            compose.waitForIdle()
        }
        assertEquals(1, reads)
        compose.runOnIdle { controller.onCleared() }
    }

    private fun slotHeight(): Int =
        compose
            .onNodeWithTag("slot")
            .fetchSemanticsNode()
            .size.height

    /** An open group chat of this account whose linked-device answers come from [readiness]. */
    private fun overviewController(
        admin: Boolean = false,
        readMlsState: (suspend () -> AppGroupMlsStateFfi)? = null,
        readiness: suspend () -> AccountDevicesReadinessFfi,
    ): ConversationController {
        val self = ConversationTimelineTestIds.ACCOUNT_ID
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val snapshot = groupConversationSnapshotFixture("Weekend hikers", admin = admin)
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { self },
                accounts = listOf(UiOtherFixtures.account(account, self)),
                activeAccountRef = account,
                profileReader = { null },
                initialMarmotRuntime = overviewRuntime(self, readiness, readMlsState ?: { snapshot.details.mlsState }),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val member = AppGroupMemberRecordFfi(memberIdHex = self, account = account, local = true)
        return ConversationController(
            state,
            snapshot.details.group,
            GroupMemberSnapshot(listOf(member)),
            initialIsDm = false,
            groupSnapshotReader = { _, _ -> snapshot },
        ).apply { membersVerified = true }
    }
}
