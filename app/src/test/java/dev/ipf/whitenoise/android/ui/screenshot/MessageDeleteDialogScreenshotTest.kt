package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteBreakdown
import dev.ipf.whitenoise.android.ui.conversation.messages.BatchMessageDeleteDialog
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDeleteDialog
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pixel baselines for the unified delete dialog: both scopes offered, the
 * compact delete-for-me-only variant, the moderator copy for removing another
 * member's group message, all three themes, a doubled font scale, and RTL
 * with a long sender name. Captures the actual Material dialog window.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageDeleteDialogScreenshotTest : ShotsComposeTest() {
    private val bothScopes = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true)
    private val localOnly = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = false)

    private fun renderDialog(
        capability: MessageDeleteCapability = bothScopes,
        mine: Boolean = true,
        look: ShotsLook = ShotsLook.Light,
        senderDisplayName: String = "Member",
    ) {
        composeRule.setThemedContent(look) {
            MessageDeleteDialog(
                capability = capability,
                mine = mine,
                senderDisplayName = senderDisplayName,
                deleteInFlight = false,
                onDeleteForEveryone = {},
                onDeleteForMe = {},
                onDismissRequest = {},
            )
        }
    }

    private fun capture(name: String) {
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }

    @Test fun bothScopesLight() {
        renderDialog()
        capture("message_delete_dialog_both_light")
    }

    @Test fun bothScopesDark() {
        renderDialog(look = ShotsLook.Dark)
        capture("message_delete_dialog_both_dark")
    }

    @Test fun bothScopesAmoled() {
        renderDialog(look = ShotsLook.Amoled)
        capture("message_delete_dialog_both_amoled")
    }

    @Test fun deleteForMeOnlyStaysCompact() {
        renderDialog(capability = localOnly, mine = false)
        capture("message_delete_dialog_local_only_light")
    }

    @Test fun moderatorCopyForAnotherMembersMessage() {
        renderDialog(mine = false, look = ShotsLook.Dark, senderDisplayName = "Maple Bat")
        val app = RuntimeEnvironment.getApplication()
        val title = app.getString(R.string.confirm_delete_member_message_title, "Maple Bat")
        composeRule.onNodeWithText(title).assertExists()
    }

    @Test fun largeFontScaleKeepsChoicesReadable() {
        RuntimeEnvironment.setFontScale(2f)
        try {
            renderDialog()
            capture("message_delete_dialog_font_scale_2x_light")
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test fun rtlWithLongSenderNameWraps() {
        renderDialog(
            mine = false,
            look = ShotsLook(rtl = true),
            senderDisplayName = "عضو المجموعة ذو الاسم الطويل جدا للتجربة",
        )
        capture("message_delete_dialog_rtl_long_name_light")
    }

    @Test fun batchMixedLight() {
        composeRule.setThemedContent {
            BatchMessageDeleteDialog(
                selectedCount = 3,
                breakdown = BatchDeleteBreakdown(deleteForEveryone = 2, hideLocally = 1),
                deleteInFlight = false,
                onDeleteForEveryone = {},
                onDeleteForMe = {},
                onDismissRequest = {},
            )
        }
        capture("message_delete_dialog_batch_mixed_light")
    }
}
