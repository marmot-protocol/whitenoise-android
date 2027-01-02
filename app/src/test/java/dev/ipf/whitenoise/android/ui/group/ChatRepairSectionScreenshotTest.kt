package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatRepairNotice
import dev.ipf.whitenoise.android.state.chatRepairUncheckedNotice
import dev.ipf.whitenoise.android.state.repairNotice
import dev.ipf.whitenoise.android.state.siblingRepair
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import org.junit.Test
import org.robolectric.annotation.Config

/** The repair action with its progress and results, at the width of the chat details page. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRepairSectionScreenshotTest : ShotsComposeTest() {
    private val running = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED)
    private val failed =
        siblingRepair(SiblingChatRecoveryStateFfi.NO_HEALTHY_SIBLING).copy(deliveryUnverified = true)

    /** The question asked before anything is sent. */
    @Test fun confirmLight() {
        show(null, FeatureShotTheme.LIGHT)
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_repair_confirm_light.png")
    }

    /** A running repair disables the action and shows its progress. */
    @Test fun runningLight() = capture("running", running, FeatureShotTheme.LIGHT)

    /** The running row is the size and position reference for a pending offer. */
    @Test fun runningAmoled() = capture("running", running, FeatureShotTheme.AMOLED)

    /** A finished repair reads as information, not as an error. */
    @Test fun doneLight() = capture("done", siblingRepair(SiblingChatRecoveryStateFfi.HEALED), FeatureShotTheme.LIGHT)

    /** A copy that waits for the user offers the restore review inside the result. */
    @Test fun reviewDark() {
        capture("review", siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION), FeatureShotTheme.DARK)
    }

    /** A pending offer is visible beside the existing repair row. */
    @Test fun offerAmoled() {
        show(siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION), FeatureShotTheme.AMOLED)
        composeRule.onNodeWithText("Repair offer from linked device").assertIsDisplayed()
        composeRule.onNodeWithTag(CHAT_REPAIR_NOTICE_TAG).assertDoesNotExist()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_repair_offer_amoled.png")
    }

    /** The same dialog presents both decisions in the black theme. */
    @Test fun offerDialogAmoled() = captureOfferDialog(FeatureShotTheme.AMOLED)

    /** The offer dialog keeps both decisions reachable at large text in RTL. */
    @Test fun offerDialogLargeRtl() = captureOfferDialog(FeatureShotTheme.LARGE_RTL)

    /** A failed repair with uncertain delivery, in the light theme. */
    @Test fun failedLight() = capture("failed", failed, FeatureShotTheme.LIGHT)

    /** The same failure on the AMOLED surface. */
    @Test fun failedAmoled() = capture("failed", failed, FeatureShotTheme.AMOLED)

    /** The longest result wraps without clipping at 200% text in a right-to-left layout. */
    @Test fun failedLargeRtl() = capture("failed", failed, FeatureShotTheme.LARGE_RTL)

    /** An unknown result offers only another check, and the repair action stays off. */
    @Test fun uncheckedLight() = capture("unchecked", null, FeatureShotTheme.LIGHT, chatRepairUncheckedNotice(false))

    /** While that check runs its button shows progress. */
    @Test fun checkingDark() = capture("checking", null, FeatureShotTheme.DARK, chatRepairUncheckedNotice(true))

    /** Opens the actual dialog and verifies that both decisions are visible before recording. */
    private fun captureOfferDialog(theme: FeatureShotTheme) {
        show(
            siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION).copy(deliveryUnverified = true),
            theme,
            fillScreen = true,
        )
        composeRule.onNodeWithTag(CHAT_REPAIR_ACTION_TAG).performClick()
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithText(context.getString(R.string.chat_repair_confirm)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.decline)).assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/chat_repair_offer_dialog_${theme.slug}.png")
    }

    /** Records the card with the result of [repair], after checking that the result is on screen. */
    private fun capture(
        state: String,
        repair: SiblingChatRecoveryStatusFfi?,
        theme: FeatureShotTheme,
        notice: ChatRepairNotice? = repair?.repairNotice(),
    ) {
        show(repair, theme, notice)
        composeRule.onNodeWithTag(CHAT_REPAIR_NOTICE_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_repair_${state}_${theme.slug}.png")
    }

    /** Shows the card as Chat info lays it out, without a result when [repair] is null. */
    private fun show(
        repair: SiblingChatRecoveryStatusFfi?,
        theme: FeatureShotTheme,
        notice: ChatRepairNotice? = repair?.repairNotice(),
        fillScreen: Boolean = false,
    ) {
        val invitation = GroupRejoinInvitationFfi("welcome", "own", epoch = 1uL, localStateToken = "token")
        composeRule.setFeatureShotContent(theme.darkTheme, theme.amoled, theme.fontScale, theme.rtl) {
            Column(
                Modifier
                    .width(360.dp)
                    .then(if (fillScreen) Modifier.fillMaxHeight() else Modifier)
                    .background(MaterialTheme.colorScheme.background)
                    .padding(vertical = 16.dp),
            ) {
                ChatRepairCard(
                    notice = notice,
                    status =
                        featureRecoveryStatus(
                            rejoinInvitations = listOfNotNull(invitation.takeIf { notice?.needsConfirmation == true }),
                        ).copy(siblingRecovery = repair),
                    busy = false,
                    ownerKey = Unit,
                    onRepair = {},
                    onCheckAgain = {},
                    inviterName = { "Marmot Friend" },
                    inviterIdentity = { "npub1trustedinviter" },
                    onConfirmRejoin = {},
                    onDeclineRejoin = {},
                )
            }
        }
    }
}
