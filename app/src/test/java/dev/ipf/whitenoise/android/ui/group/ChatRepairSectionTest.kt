package dev.ipf.whitenoise.android.ui.group

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.siblingRepair
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The repair action on the real details screen: when it is offered, what a tap asks MDK, and what follows. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRepairSectionTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val self = AppGroupMemberRecordFfi(memberIdHex = SELF_HEX, account = ACCOUNT_REF, local = true)
    private val peer = AppGroupMemberRecordFfi(memberIdHex = PEER_HEX, account = null, local = false)
    private var devices: () -> List<LinkedDeviceFfi> = { listOf(device("this", isThisDevice = true), device("other")) }
    private var status = featureRecoveryStatus(groupIdHex = GROUP_HEX)
    private var readStatus: () -> GroupRecoveryStatusFfi = { status }
    private var afterRequest: () -> Unit = {}
    private lateinit var controller: ConversationController
    private val requests = mutableListOf<List<Any?>>()
    private val confirmed = mutableListOf<Any?>()
    private val offerAnswers = mutableListOf<Pair<String, List<Any?>>>()

    /** Nothing is sent before the confirmation, which sends one request and then shows MDK's answer. */
    @Test
    fun confirmingAsksMdkOnceAndShowsProgress() {
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_NOTICE_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm_message)).assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<List<Any?>>(), requests)

        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(listOf<Any?>(ACCOUNT_REF, GROUP_HEX)), requests)
        composeRule
            .onNode(
                hasText(app.getString(R.string.chat_repair_looking)) and
                    hasAnyAncestor(
                        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
                    ),
                useUnmergedTree = true,
            ).performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertIsNotEnabled()
    }

    /** Back leaves the offer pending. Declining answers it without opening a new repair. */
    @Test
    fun backLeavesTheOfferPendingUntilTheUserDeclinesIt() {
        status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION))
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_offer_title)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_offer_delivery_warning)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm)).assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm)).assertDoesNotExist()
        assertEquals(emptyList<Pair<String, List<Any?>>>(), offerAnswers)
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performClick()
        composeRule.onNodeWithText(app.getString(R.string.decline)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_stopped)).performScrollTo().assertIsDisplayed()
        assertEquals(listOf("cancelSiblingChatResync" to listOf<Any?>(ACCOUNT_REF, GROUP_HEX)), offerAnswers)
        assertEquals(emptyList<List<Any?>>(), requests)
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertIsEnabled()
    }

    /** The first repair decision shows the warning when existing sends have uncertain delivery. */
    @Test
    fun anArrivingOfferWarnsBeforeAccepting() {
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        status =
            status.copy(
                siblingRecovery =
                    siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
                        .copy(deliveryUnverified = true),
            )
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_offer_title)).assertIsDisplayed()
        val warningText = app.getString(R.string.chat_repair_offer_delivery_warning)
        val warning = composeRule.onNodeWithText(warningText).assertIsDisplayed()
        val repair = composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm)).assertIsDisplayed()
        assertTrue(warning.getUnclippedBoundsInRoot().bottom <= repair.getUnclippedBoundsInRoot().top)
        assertEquals(emptyList<Pair<String, List<Any?>>>(), offerAnswers)
    }

    /** The visible header announces an offer even when its action is scrolled out of view. */
    @Test
    @Config(qualifiers = "en-w360dp-h440dp-mdpi")
    fun anOfferUpdatesTheVisibleAnnouncementWithTheRepairActionOffscreen() {
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertIsNotDisplayed()
        composeRule.runOnIdle {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            status = status.copy(siblingRecovery = offer)
            controller.appState.launchMutation { controller.groupRecovery.refreshGroupRecoveryStatus() }
        }
        val announcement = app.getString(R.string.chat_repair_review)
        composeRule
            .onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        announcement,
                    ),
                useUnmergedTree = true,
            ).assertIsDisplayed()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertIsNotDisplayed()
    }

    /** A refused reply leaves the same offer visible and permits another review. */
    @Test
    fun aRefusedAnswerAppearsBesideTheOfferAndCanBeRetried() {
        status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION))
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm)).performClick()
        composeRule
            .onNodeWithText(app.getString(R.string.chat_repair_offer_failed))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag(CHAT_REPAIR_ACTION_TAG)
            .assertIsEnabled()
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_confirm)).assertIsDisplayed()
        assertEquals(listOf("confirmSiblingChatResync" to listOf<Any?>(ACCOUNT_REF, GROUP_HEX)), offerAnswers)
    }

    /** Another device's copy is accepted only through the restore review that rejoin invitations already use. */
    @Test
    fun aCopyThatNeedsConfirmationOpensTheRestoreReview() {
        openRestoreReview(deliveryUnverified = false)
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_messages_missing)).assertDoesNotExist()
        assertEquals(emptyList<Any?>(), confirmed)
        composeRule.onNodeWithText("Restore group").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf<Any?>(ACCOUNT_REF, "welcome", "token"), confirmed)
    }

    /** The dialog must carry the warning even when the underlying Chat info notice is obscured. */
    @Test
    fun restoreReviewWarnsBeforeReplacingTheLocalCopy() {
        openRestoreReview(deliveryUnverified = true)
        val warning = hasText(app.getString(R.string.chat_repair_messages_missing))
        composeRule.onNode(warning and hasAnyAncestor(isDialog())).assertIsDisplayed()
        assertEquals(emptyList<Any?>(), confirmed)
    }

    /** Opens the restore dialog from the repair notice with the delivery status supplied by MDK. */
    private fun openRestoreReview(deliveryUnverified: Boolean) {
        val invitation = GroupRejoinInvitationFfi("welcome", PEER_HEX, epoch = 1uL, localStateToken = "token")
        status =
            status.copy(
                siblingRecovery =
                    siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION)
                        .copy(deliveryUnverified = deliveryUnverified),
                rejoinInvitations = listOf(invitation),
            )
        render()
        composeRule
            .onNode(
                hasText("Review restore from", substring = true) and
                    hasAnyAncestor(hasTestTag(CHAT_REPAIR_NOTICE_TAG)),
            ).performScrollTo()
            .performClick()
    }

    /** When MDK starts repairing by itself while the question is open, there is nothing left to confirm. */
    @Test
    fun aRepairThatStartsMeanwhileCannotBeConfirmed() {
        var current by mutableStateOf<GroupRecoveryStatusFfi>(status)
        composeRule.setUiOtherContent {
            ChatRepairCard(
                notice = null,
                status = current,
                busy = false,
                ownerKey = Unit,
                onRepair = { error("a repair is already running") },
                onCheckAgain = {},
                inviterName = { it },
                inviterIdentity = { it },
                onConfirmRejoin = {},
                onDeclineRejoin = {},
            )
        }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsEnabled()
        current = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
        composeRule.onNodeWithTag("confirmation.confirm").assertIsNotEnabled()
    }

    /** RC4 can heal a chat without confirming delivery of earlier sends or identifying individual messages. */
    @Test
    fun healedRepairWarnsWhenDeliveryIsUnverifiedWithoutMissingIds() {
        val healed = siblingRepair(SiblingChatRecoveryStateFfi.HEALED).copy(deliveryUnverified = true)
        status = status.copy(siblingRecovery = healed)
        render()
        composeRule
            .onNodeWithText(app.getString(R.string.chat_repair_done))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_messages_missing)).assertExists()
    }

    /** A successful repair with no delivery concern keeps the ordinary success message. */
    @Test
    fun healedRepairWithoutDeliveryRiskHasNoWarning() {
        status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.HEALED))
        render()
        composeRule
            .onNodeWithText(app.getString(R.string.chat_repair_done))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_messages_missing)).assertDoesNotExist()
    }

    /** A failed repair stays retryable and also says that some of the user's messages may be missing elsewhere. */
    @Test
    fun aFailedRepairMentionsMissingMessagesAndCanBeTriedAgain() {
        status =
            status.copy(
                siblingRecovery =
                    siblingRepair(SiblingChatRecoveryStateFfi.NO_HEALTHY_SIBLING, missingOwnMessages = listOf("m")),
            )
        render()
        composeRule
            .onNodeWithText(app.getString(R.string.chat_repair_no_working_copy))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_messages_missing)).assertExists()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().assertIsEnabled()
    }

    /** Without another linked device, or without an answer about them, there is nothing to repair from. */
    @Test
    fun anAccountWithoutAnotherDeviceIsNotOfferedTheRepair() {
        devices = { listOf(device("this", isThisDevice = true)) }
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** A device list MDK could not give offers nothing. */
    @Test
    fun anUnreadDeviceListOffersNoRepair() {
        devices = { throw MarmotKitException.Refused("roster_unsupported") }
        render()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** A group update during the request and a failed read leave the result unknown: Retry checks it, and only that. */
    @Test
    fun anUnknownResultOffersACheckAndNoSecondRepair() {
        status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.HEALED))
        render()
        afterRequest = {
            controller.applyGroupStateForTest(controller.group)
            readStatus = { error("MDK cannot answer") }
        }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertIsNotEnabled()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_done)).assertDoesNotExist()
        composeRule
            .onNodeWithText(app.getString(R.string.group_recovery_check_failed))
            .performScrollTo()
            .assertIsDisplayed()

        readStatus = { status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED)) }
        composeRule.onNodeWithText(app.getString(R.string.retry)).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.chat_repair_running)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        assertEquals(1, requests.size)
    }

    /** An account that has left the chat has no copy to repair. */
    @Test
    fun aChatTheAccountLeftIsNotOfferedTheRepair() {
        render(members = listOf(peer))
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** A frozen copy needs the repair most, and its member list may never load. */
    @Test
    fun aFrozenChatWithoutAMemberListIsOfferedTheRepair() {
        render(members = emptyList()) { copy(unrecoverable = true) }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performScrollTo().assertIsEnabled()
    }

    /** Leaving ends the offer for a frozen copy too. */
    @Test
    fun aFrozenChatTheAccountLeftIsNotOfferedTheRepair() {
        render(members = emptyList()) { copy(unrecoverable = true, selfMembership = SelfMembershipFfi.LEFT) }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** So does being removed from it. */
    @Test
    fun aFrozenChatTheAccountWasRemovedFromIsNotOfferedTheRepair() {
        render(members = emptyList()) { copy(unrecoverable = true, selfMembership = SelfMembershipFfi.REMOVED) }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** An invitation that was not accepted has nothing to repair, frozen or not. */
    @Test
    fun aFrozenInvitationIsNotOfferedTheRepair() {
        render(members = emptyList()) { copy(unrecoverable = true, pendingConfirmation = true) }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** A chat that ended stays ended. */
    @Test
    fun aFrozenChatThatWasDisbandedIsNotOfferedTheRepair() {
        render(members = emptyList()) { copy(unrecoverable = true, disbanded = true) }
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).assertDoesNotExist()
    }

    /** Composes the real details screen of a [group] with [members], over a runtime that answers from this test. */
    private fun render(
        members: List<AppGroupMemberRecordFfi> = listOf(self, peer),
        group: AppGroupRecordFfi.() -> AppGroupRecordFfi = { this },
    ) {
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { SELF_HEX },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { null },
                initialMarmotRuntime = AppMarmotRuntime("test", runtime()),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        controller =
            ConversationController(
                appState = appState,
                initialGroup = UiOtherFixtures.groupRecord(GROUP_HEX, "nostr-$GROUP_HEX").copy(name = "Hikers").group(),
                initialMemberSnapshot = GroupMemberSnapshot(members),
                initialIsDm = false,
                groupRecoveryStatusReader = { _, _ -> readStatus() },
                historyNoticesReader = { emptyList() },
            )
        composeRule.setUiOtherContent(darkTheme = false) {
            GroupDetailsScreen(
                appState = appState,
                controller = controller,
                onBack = {},
                onLeft = {},
                onOpenSearch = {},
            )
        }
        composeRule.waitForIdle()
    }

    /** Answers the device list and the repair, and fails every other native call as an unavailable runtime would. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            when (method.name.substringBefore('-')) {
                "linkedDevices" -> devices()
                "npub" -> "npub1${arguments.first()}"
                "requestSiblingChatResync" -> answerRepair(arguments)
                "confirmSiblingChatResync" -> {
                    offerAnswers += method.name to arguments.dropLast(1)
                    throw MarmotKitException.TransportClosed()
                }
                "cancelSiblingChatResync" -> {
                    offerAnswers += method.name to arguments.dropLast(1)
                    status = status.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.CANCELLED))
                    status
                }
                "confirmGroupRejoin" -> {
                    confirmed.addAll(arguments.dropLast(1))
                    throw MarmotKitException.TransportClosed()
                }
                else -> throw MarmotKitException.TransportClosed()
            }
        } as MarmotInterface

    /** Records which chat the repair was asked for and answers with [status]. */
    private fun answerRepair(arguments: Array<out Any?>): GroupRecoveryStatusFfi {
        requests += arguments.dropLast(1)
        afterRequest()
        return status
    }

    /** An active linked device in [slot]. */
    private fun device(
        slot: String,
        isThisDevice: Boolean = false,
    ) = LinkedDeviceFfi(
        slotIdHex = slot,
        isThisDevice = isThisDevice,
        label = slot,
        client = "White Noise",
        platform = "Android",
        linkedAt = 1uL,
        linkedBySlotIdHex = null,
        status = LinkedDeviceStatusFfi.ACTIVE,
        addToAllChats = true,
        bringHistory = false,
        keepWhileInactive = false,
        lastActiveAt = null,
        inactive = false,
        removalPending = false,
    )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val SELF_HEX = "self-a"
        const val PEER_HEX = "peer-b"
        const val GROUP_HEX = "group-a"
    }
}
