package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.groupRecoveryReadFailureIsPresentable
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupRecoveryCardScreenshotTest : ShotsComposeTest() {
    /** Captures the recovery summary and the evidence shown before a state-replacing rejoin. */
    @Test fun invitationReviewShowsAuthenticatedInviterAndTrustWarning() {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status =
                        GroupRecoveryStatusFfi(
                            groupIdHex = "group",
                            automaticRecoveryFailed = true,
                            pendingReinvites = 1u,
                            failedReinvites = 1u,
                            rejoinInvitations =
                                listOf(
                                    GroupRejoinInvitationFfi(
                                        welcomeIdHex = "welcome",
                                        welcomerAccountIdHex = "welcomer",
                                        epoch = 9u,
                                        localStateToken = "token",
                                    ),
                                ),
                        ),
                    busy = false,
                    inviterName = { "Marmot Friend" },
                    inviterIdentity = { "npub1trustedinviter" },
                    onConfirm = {},
                    onDecline = {},
                    modifier = Modifier.width(360.dp).testTag("group-recovery-card"),
                )
            }
        }
        composeRule.onNodeWithTag("group-recovery-card").captureRoboImage(
            "src/test/snapshots/group_recovery_card_light.png",
        )
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 9").performClick()
        composeRule
            .onNodeWithText(
                "Only rejoin if you trust this invitation. " +
                    "A newer group version alone does not make it trustworthy.",
            ).assertExists()
        composeRule.onNodeWithText("Invited by Marmot Friend\nnpub1trustedinviter").assertExists()
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/group_recovery_confirmation_light.png",
        )
    }

    /** The confirmation says this recovers a group copy already on the device, unlike routine joining. */
    @Test fun invitationReviewExplainsRecoveryDiffersFromJoining() {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status = statusWith(offer("welcome", 9u)),
                    busy = false,
                    inviterName = { "Marmot Friend" },
                    inviterIdentity = { "npub1trustedinviter" },
                    onConfirm = {},
                    onDecline = {},
                )
            }
        }
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 9").performClick()
        composeRule.onNodeWithText("Recover this group?").assertExists()
        composeRule
            .onNodeWithText(
                "This is a recovery offer for a copy of this group already on this device, not a routine " +
                    "invitation. Accepting replaces this device’s encryption data for the group. " +
                    "Your existing message history stays on this device.",
            ).assertExists()
        composeRule.onNodeWithText("Invited by Marmot Friend\nnpub1trustedinviter").assertExists()
        composeRule.onNodeWithText("Recover group").assertExists()
    }

    /** An offer the engine retires disappears from the card and from an open review dialog. */
    @Test fun aRetiredOfferLeavesTheCardAndTheOpenDialog() {
        var status by mutableStateOf(statusWith(offer("old", 9u), offer("valid", 12u)))
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status = status,
                    busy = false,
                    inviterName = { "Marmot Friend" },
                    inviterIdentity = { "npub1trustedinviter" },
                    onConfirm = {},
                    onDecline = {},
                )
            }
        }
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 9").performClick()
        composeRule.onNodeWithText("Recover this group?").assertExists()
        composeRule.runOnIdle { status = statusWith(offer("valid", 12u)) }
        composeRule.onNodeWithText("Recover this group?").assertDoesNotExist()
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 9").assertDoesNotExist()
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 12").assertExists()
        composeRule.runOnIdle { status = statusWith() }
        composeRule.onNodeWithText("Review recovery offer from Marmot Friend · epoch 12").assertDoesNotExist()
    }

    private fun offer(
        welcome: String,
        epoch: ULong,
    ) = GroupRejoinInvitationFfi(
        welcomeIdHex = welcome,
        welcomerAccountIdHex = "welcomer",
        epoch = epoch,
        localStateToken = "token-$welcome",
    )

    private fun statusWith(vararg offers: GroupRejoinInvitationFfi) =
        GroupRecoveryStatusFfi(
            groupIdHex = "group",
            automaticRecoveryFailed = false,
            pendingReinvites = 0u,
            failedReinvites = 0u,
            rejoinInvitations = offers.toList(),
        )

    /** Captures the non-blocking retry state for an advisory recovery read failure. */
    @Test fun failedStatusReadOffersRetryWithoutHidingTheConversation() {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status = null,
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    readFailed = true,
                    onRetry = {},
                    modifier = Modifier.width(360.dp).testTag("group-recovery-card"),
                )
            }
        }
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertExists()
        composeRule.onNodeWithText("Retry").assertExists()
        composeRule.onNodeWithTag("group-recovery-card").captureRoboImage(
            "src/test/snapshots/group_recovery_retry_light.png",
        )
    }

    /** A healthy group — the state a successful create lands in — renders no recovery chrome at all. */
    @Test fun aHealthyGroupShowsNeitherTheFailureCopyNorRetry() {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status =
                        GroupRecoveryStatusFfi(
                            groupIdHex = "group",
                            automaticRecoveryFailed = false,
                            pendingReinvites = 0u,
                            failedReinvites = 0u,
                            rejoinInvitations = emptyList(),
                        ),
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    readFailed = false,
                    onRetry = {},
                    modifier = Modifier.width(360.dp).testTag("group-recovery-card"),
                )
            }
        }
        composeRule.onNodeWithTag("group-recovery-card").assertDoesNotExist()
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
    }

    /** Captures the clean conversation chrome retained after an exhausted transient worker read. */
    @Test fun aTransientWorkerClosureWithoutRecoveryEvidenceShowsNoCard() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(
                    modifier = Modifier.width(360.dp).height(180.dp).testTag("healthy-conversation"),
                    color = MaterialTheme.colorScheme.background,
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
            }
        }
        composeRule.onNodeWithText("Couldn’t check group recovery. Try again.").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        composeRule.onNodeWithTag("healthy-conversation").captureRoboImage(
            "src/test/snapshots/group_recovery_transient_read_hidden_light.png",
        )
    }

    /** A group-scoped history notice explains the gap and lets only the user dismiss it. */
    @Test fun historyNoticeLight() = captureHistoryNotice(dark = false, amoled = false, largeRtl = false)

    /** Wide RTL and large typography keep the history notice and its Dismiss action reachable. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun historyNoticeAmoledLargeRtl() = captureHistoryNotice(dark = true, amoled = true, largeRtl = true)

    /** A notice raised by a rejoin says so, instead of the general missing-messages wording. */
    @Test fun rejoinHistoryNoticeLight() = captureRejoinNotice(dark = false, largeRtl = false)

    /** The longer rejoin wording still wraps with its Dismiss action reachable in dark, large RTL. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun rejoinHistoryNoticeDarkLargeRtl() = captureRejoinNotice(dark = true, largeRtl = true)

    /** Without a notice id there is nothing to dismiss, so no Dismiss action is offered. */
    @Test fun historyNoticeWithoutIdsOffersNoDismiss() {
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupRecoveryCard(
                    status = historyNoticeStatus(noticeIds = emptyList()),
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                )
            }
        }
        composeRule.onNodeWithText("Some earlier messages in this chat may be missing.").assertExists()
        composeRule.onNodeWithText("Dismiss").assertDoesNotExist()
    }

    /** Renders a rejoin's history notice without AMOLED and records its screenshot baseline. */
    private fun captureRejoinNotice(
        dark: Boolean,
        largeRtl: Boolean,
    ) = captureHistoryNotice(dark = dark, amoled = false, largeRtl = largeRtl, rejoined = true)

    private fun captureHistoryNotice(
        dark: Boolean,
        amoled: Boolean,
        largeRtl: Boolean,
        rejoined: Boolean = false,
    ) {
        var dismissals = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                GroupRecoveryCard(
                    status = historyNoticeStatus(noticeIds = listOf("d".repeat(48))),
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    onDismissHistoryNotices = { dismissals++ },
                    historyRejoined = rejoined,
                    modifier = Modifier.width(if (largeRtl) 600.dp else 360.dp).testTag("group-recovery-card"),
                )
            }
        }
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
            .onNodeWithTag("group-recovery-card")
            .captureRoboImage("src/test/snapshots/group_recovery_history_notice_$name.png")
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    /** Retry scrolls into view above the composer and fires once at 200% text. */
    @Test fun retryRemainsReachableWhenEmptyTimelineRecoveryOverflows() {
        var retries = 0
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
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
        }
        val retry = composeRule.onNodeWithText("Retry")
        retry.assertIsNotDisplayed()
        retry.performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    private fun historyNoticeStatus(noticeIds: List<String>) =
        GroupRecoveryStatusFfi(
            groupIdHex = "group",
            automaticRecoveryFailed = false,
            pendingReinvites = 0u,
            failedReinvites = 0u,
            rejoinInvitations = emptyList(),
            historyMayBeIncomplete = true,
            historyNoticeIds = noticeIds,
        )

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
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                GroupRecoveryCard(
                    status = null,
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    readFailed = true,
                    onRetry = { retries++ },
                    modifier = Modifier.width(if (largeRtl) 600.dp else 360.dp).testTag("group-recovery-card"),
                )
            }
        }
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
        val name = if (largeRtl) "amoled_large_rtl" else "dark"
        composeRule
            .onNodeWithTag("group-recovery-card")
            .captureRoboImage("src/test/snapshots/group_recovery_retry_$name.png")
    }
}
