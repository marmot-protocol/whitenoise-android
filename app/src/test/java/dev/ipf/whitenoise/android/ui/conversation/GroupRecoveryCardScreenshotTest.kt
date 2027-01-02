package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.groupRecoveryReadFailureIsPresentable
import dev.ipf.whitenoise.android.state.siblingRepair
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupRecoveryCardScreenshotTest : ShotsComposeTest() {
    /** Captures the recovery summary and the evidence shown before a state-replacing rejoin. */
    @Test fun invitationReviewShowsAuthenticatedInviterAndTrustWarning() {
        renderCard(
            status =
                featureRecoveryStatus(
                    automaticRecoveryFailed = true,
                    pendingReinvites = 1u,
                    failedReinvites = 1u,
                    rejoinInvitations = listOf(offer("welcome", "welcomer", token = "token")),
                ),
            inviterName = { "Marmot Friend" },
            inviterIdentity = { "npub1trustedinviter" },
            modifier = Modifier.width(360.dp).testTag(CARD_TAG),
        )
        composeRule.onNodeWithText("Group recovery").assertIsDisplayed()
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/group_recovery_card_light.png")
        composeRule.onNodeWithText("Review restore from Marmot Friend").performClick()
        composeRule
            .onNodeWithText("Only restore if you trust them. A newer group version alone isn’t proof.")
            .assertExists()
        composeRule.onNodeWithText(DELIVERY_WARNING).assertDoesNotExist()
        composeRule.onNodeWithText("From Marmot Friend\nnpub1trustedinviter").assertExists()
        composeRule.onNodeWithText("Replaces this device’s group encryption data. Your messages stay.").assertExists()
        composeRule.onNodeWithText("Restore group").assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_recovery_confirmation_light.png")
    }

    /** A pending repair offer appears by itself and continuing it answers the offer. */
    @Test fun conversationCanAcceptAPendingRepairOffer() {
        val offer =
            siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION).copy(deliveryUnverified = true)
        var answeredOffer: Pair<SiblingChatRecoveryStatusFfi, Boolean>? = null
        composeRule.setFeatureShotContent {
            GroupRecoveryCard(
                status = statusWith().copy(siblingRecovery = offer),
                busy = false,
                inviterName = { it },
                inviterIdentity = { it },
                onConfirm = { error("The repair is waiting for its initial decision") },
                onDecline = {},
                onAnswerOffer = { answer, confirm -> answeredOffer = answer to confirm },
                modifier = Modifier.width(360.dp).testTag(CARD_TAG),
            )
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/group_recovery_repair_offer_light.png")
        composeRule.onNodeWithText("Repair offer from linked device").performClick()
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithText(context.getString(R.string.chat_repair_offer_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.chat_repair_offer_delivery_warning)).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(null, answeredOffer) }
        composeRule.onNodeWithText(context.getString(R.string.chat_repair_confirm)).performClick()
        composeRule.runOnIdle { assertEquals(offer to true, answeredOffer) }
    }

    /** A conversation can open the same repair review without passing through Chat info. */
    @Test fun conversationRepairWarnsBeforeConfirmation() {
        val repair = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION).copy(deliveryUnverified = true)
        renderCard(status = statusWith(offer("welcome", "Ann")).copy(siblingRecovery = repair))
        composeRule.onNodeWithText("Review restore from Ann").performClick()
        composeRule.onNodeWithText(DELIVERY_WARNING).assertIsDisplayed()
        composeRule.onNodeWithText("Restore group").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_recovery_delivery_warning_light.png")
    }

    /** Long identities and the extra warning must not push the trust guidance out of reach. */
    @Test fun largeRtlRepairReviewScrollsToTrustGuidance() {
        val repair = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION).copy(deliveryUnverified = true)
        renderCard(
            status = statusWith(offer("welcome", "Ann")).copy(siblingRecovery = repair),
            darkTheme = true,
            fontScale = 2f,
            rtl = true,
            inviterIdentity = { "npub1" + "a".repeat(58) },
        )
        composeRule.onNodeWithText("Review restore from Ann").performClick()
        composeRule.onNodeWithText(DELIVERY_WARNING).performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithText("Only restore if you trust them. A newer group version alone isn’t proof.")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Restore group").assertIsDisplayed()
    }

    /** An offer the engine retires disappears from the card and from an open review dialog. */
    @Test fun aRetiredOfferLeavesTheCardAndTheOpenDialog() {
        var status by mutableStateOf(statusWith(offer("old", "ann"), offer("valid", "bob")))
        composeRule.setFeatureShotContent {
            GroupRecoveryCard(
                status = status,
                busy = false,
                inviterName = { it.replaceFirstChar(Char::uppercase) },
                inviterIdentity = { "npub1$it" },
                onConfirm = {},
                onDecline = {},
            )
        }
        composeRule.onNodeWithText("Review restore from Ann").performClick()
        composeRule.onNodeWithText("Restore this group?").assertExists()
        composeRule.runOnIdle { status = statusWith(offer("valid", "bob")) }
        composeRule.onNodeWithText("Restore this group?").assertDoesNotExist()
        composeRule.onNodeWithText("Review restore from Ann").assertDoesNotExist()
        composeRule.onNodeWithText("Review restore from Bob").assertExists()
        composeRule.runOnIdle { status = statusWith() }
        composeRule.onNodeWithText("Review restore from Bob").assertDoesNotExist()
    }

    /** The confirmation stays readable with its trust line in dark, large-text RTL. */
    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun invitationReviewDarkLargeRtl() {
        renderCard(
            status = statusWith(offer("welcome", "welcomer")),
            darkTheme = true,
            fontScale = 2f,
            rtl = true,
            inviterName = { "Marmot Friend" },
            inviterIdentity = { "npub1trustedinviter" },
        )
        composeRule.onNodeWithText("Review restore from Marmot Friend").performClick()
        composeRule.onNodeWithText("Restore group").assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_recovery_confirmation_dark_large_rtl.png")
    }

    /** Captures the non-blocking retry state for an advisory recovery read failure. */
    @Test fun failedStatusReadOffersRetryWithoutHidingTheConversation() {
        renderCard(
            status = null,
            readFailed = true,
            onRetry = {},
            modifier = Modifier.width(360.dp).testTag(CARD_TAG),
        )
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertExists()
        composeRule.onNodeWithText("Retry").assertExists()
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/group_recovery_retry_light.png")
    }

    /** A healthy group — the state a successful create lands in — renders no recovery chrome at all. */
    @Test fun aHealthyGroupShowsNeitherTheFailureCopyNorRetry() {
        renderCard(
            status = featureRecoveryStatus(),
            readFailed = false,
            onRetry = {},
            modifier = Modifier.width(360.dp).testTag(CARD_TAG),
        )
        composeRule.onNodeWithTag(CARD_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
    }

    /** Captures the clean conversation chrome retained after an exhausted transient worker read. */
    @Test fun aTransientWorkerClosureWithoutRecoveryEvidenceShowsNoCard() {
        composeRule.setFeatureShotSurface(
            modifier = Modifier.width(360.dp).height(180.dp).testTag("healthy-conversation"),
            useBackgroundColor = true,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Wednesday", style = MaterialTheme.typography.labelSmall)
                Text("Earlier messages remain visible", style = MaterialTheme.typography.bodyMedium)
                GroupRecoveryCard(
                    status = null,
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    readFailed =
                        groupRecoveryReadFailureIsPresentable(
                            lastConfirmedStatus = null,
                            freshlyCreated = false,
                            failure = MarmotKitException.TransportClosed(),
                        ),
                )
            }
        }
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        composeRule
            .onNodeWithTag("healthy-conversation")
            .captureRoboImage("src/test/snapshots/group_recovery_transient_read_hidden_light.png")
    }

    /** A group-scoped history notice explains the gap and lets only the user dismiss it. */
    @Test fun historyNoticeLight() = captureHistoryNotice(dark = false, amoled = false, largeRtl = false)

    /** Wide RTL and large typography keep the history notice and its Dismiss action reachable. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun historyNoticeAmoledLargeRtl() = captureHistoryNotice(dark = true, amoled = true, largeRtl = true)

    /** A notice raised by a rejoin says so, instead of the general missing-messages wording. */
    @Test fun rejoinHistoryNoticeLight() {
        captureHistoryNotice(dark = false, amoled = false, largeRtl = false, rejoined = true)
    }

    /** The longer rejoin wording still wraps with its Dismiss action reachable in dark, large RTL. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun rejoinHistoryNoticeDarkLargeRtl() {
        captureHistoryNotice(dark = true, amoled = false, largeRtl = true, rejoined = true)
    }

    /** Without a notice id there is nothing to dismiss, so no Dismiss action is offered. */
    @Test fun historyNoticeWithoutIdsOffersNoDismiss() {
        renderCard(status = historyNoticeStatus(noticeIds = emptyList()))
        composeRule.onNodeWithText("Some earlier messages in this chat may be missing.").assertExists()
        composeRule.onNodeWithText("Dismiss").assertDoesNotExist()
    }

    private fun captureHistoryNotice(
        dark: Boolean,
        amoled: Boolean,
        largeRtl: Boolean,
        rejoined: Boolean = false,
    ) {
        var dismissals = 0
        renderCard(
            status = historyNoticeStatus(noticeIds = listOf("d".repeat(48))),
            darkTheme = dark,
            amoled = amoled,
            fontScale = if (largeRtl) 2f else 1f,
            rtl = largeRtl,
            onDismissHistoryNotices = { dismissals++ },
            historyRejoined = rejoined,
            modifier = Modifier.width(if (largeRtl) 600.dp else 360.dp).testTag(CARD_TAG),
        )
        val wording =
            if (rejoined) {
                "You rejoined this chat. Messages from before you rejoined may be missing."
            } else {
                "Some earlier messages in this chat may be missing."
            }
        composeRule.onNodeWithText(wording).assertIsDisplayed()
        val theme =
            if (amoled) {
                "amoled"
            } else if (dark) {
                "dark"
            } else {
                "light"
            }
        val name = (if (rejoined) "rejoin_" else "") + theme + if (largeRtl) "_large_rtl" else ""
        composeRule
            .onNodeWithTag(CARD_TAG)
            .captureRoboImage("src/test/snapshots/group_recovery_history_notice_$name.png")
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    /** Retry scrolls into view above the composer and fires once at 200% text. */
    @Test fun retryRemainsReachableWhenEmptyTimelineRecoveryOverflows() {
        var retries = 0
        composeRule.setFeatureShotContent(fontScale = 2f) {
            EmptyConversationRecoveryContent(
                state = ConversationEmptyState.NoMessages,
                modifier = Modifier.width(260.dp).height(192.dp).padding(bottom = 72.dp),
            ) {
                GroupRecoveryCard(
                    status = historyNoticeStatus(listOf("notice")),
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    readFailed = true,
                    onRetry = { retries++ },
                )
            }
        }
        val retry = composeRule.onNodeWithText("Retry")
        retry.assertIsNotDisplayed()
        retry.performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** Dark recovery keeps the native retry action visible within the prototype notice frame. */
    @Test fun recoveryRetryDark() = captureRetry(dark = true, amoled = false, largeRtl = false)

    /** Wide RTL and large typography retain the fixed notice maximum and an actionable retry. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun recoveryRetryAmoledLargeRtl() = captureRetry(dark = true, amoled = true, largeRtl = true)

    private fun captureRetry(
        dark: Boolean,
        amoled: Boolean,
        largeRtl: Boolean,
    ) {
        var retries = 0
        renderCard(
            status = null,
            darkTheme = dark,
            amoled = amoled,
            fontScale = if (largeRtl) 2f else 1f,
            rtl = largeRtl,
            readFailed = true,
            onRetry = { retries++ },
            modifier = Modifier.width(if (largeRtl) 600.dp else 360.dp).testTag(CARD_TAG),
        )
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
        val name = if (largeRtl) "amoled_large_rtl" else "dark"
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/group_recovery_retry_$name.png")
    }

    @Suppress("LongParameterList")
    private fun renderCard(
        status: GroupRecoveryStatusFfi?,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean? = null,
        inviterName: (String) -> String = { it },
        inviterIdentity: (String) -> String = { it },
        readFailed: Boolean = false,
        onRetry: () -> Unit = {},
        onDismissHistoryNotices: () -> Unit = {},
        historyRejoined: Boolean = false,
        modifier: Modifier = Modifier,
    ) {
        composeRule.setFeatureShotContent(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, rtl = rtl) {
            GroupRecoveryCard(
                status = status,
                busy = false,
                inviterName = inviterName,
                inviterIdentity = inviterIdentity,
                onConfirm = {},
                onDecline = {},
                readFailed = readFailed,
                onRetry = onRetry,
                onDismissHistoryNotices = onDismissHistoryNotices,
                historyRejoined = historyRejoined,
                modifier = modifier,
            )
        }
    }

    /** One offer from [welcomer] with a token derived from [welcome]. */
    private fun offer(
        welcome: String,
        welcomer: String,
        token: String = "token-$welcome",
    ) = GroupRejoinInvitationFfi(
        welcomeIdHex = welcome,
        welcomerAccountIdHex = welcomer,
        epoch = 9u,
        localStateToken = token,
    )

    private fun statusWith(vararg offers: GroupRejoinInvitationFfi) =
        featureRecoveryStatus(
            rejoinInvitations = offers.toList(),
        )

    private fun historyNoticeStatus(noticeIds: List<String>) =
        featureRecoveryStatus(
            historyMayBeIncomplete = true,
            historyNoticeIds = noticeIds,
        )

    private companion object {
        const val DELIVERY_WARNING =
            "Some of your messages may not have reached others. They won’t be sent again automatically."
        const val CARD_TAG = "group-recovery-card"
    }
}
