package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientActions
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientContent
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientLookupFeedback
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientLookupActions
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerFullScreenContent
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Test
import org.robolectric.annotation.Config

/** Actual recipient and sender pickers with a verified contact and an account without a name. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class RecipientIdentityScreenshotTest : ShotsComposeV2Test() {
    /** Shows a selected official account beside ordinary and unnamed contacts. */
    @Test fun newGroupAmoled() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val support =
            NewMessagePerson(
                RecipientSearch.Candidate(hex, "White Noise Support", SupportContact.NPUB),
                IdentityFormatter.short(SupportContact.NPUB, prefix = 10, suffix = 8),
                null,
            )
        val short = IdentityFormatter.short(KEY, prefix = 10, suffix = 8)
        val unnamed = NewMessagePerson(RecipientSearch.Candidate("a".repeat(64), short, KEY), short, null)
        val friend = NewMessagePerson(RecipientSearch.Candidate("b".repeat(64), "Mira", ""), null, null)
        composeRule.setThemedSurface(ShotsLook.Amoled) {
            NewGroupRecipientContent(
                query = TextFieldState(),
                people = listOf(support, friend, unnamed),
                selected = listOf(support),
                lookup = RecipientLookupFeedback(),
                actions = NewGroupRecipientActions({}, {}, {}, {}, recipientLookupActions(), {}, { _, _ -> }),
                isValidNpub = { true },
            )
        }
        composeRule
            .onNodeWithTag("new_group.screen")
            .captureRoboImage("src/test/snapshots/new_group_official_amoled.png")
    }

    /** Shows the fallback public key once in the full sender row. */
    @Test fun unnamedSenderAmoled() = share(ShotsLook.Amoled, "share_sender_key_amoled.png")

    /** Checks the compact fallback at large text sizes in a right-to-left layout. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-land-mdpi")
    fun compactSenderLightLargeRtl() = share(ShotsLook.LargeRtl, "share_sender_key_compact_large_rtl.png")

    /** Renders the share picker with the public key as the sender name. */
    private fun share(
        look: ShotsLook,
        file: String,
    ) {
        val account = testAccount(KEY, "a".repeat(64))
        val state =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                profiles = mutableMapOf(PEER_A to profile(displayName = "Mira")),
                accounts = listOf(account),
                activeAccountRef = account.label,
            )
        state.profiles.npubs.put(account.accountIdHex, KEY)
        composeRule.setScaledSurface(look) {
            ShareChatPickerFullScreenContent(
                appState = state,
                requestId = "sender-key",
                payload = SharePayload("Meet at noon?", emptyList(), "text/plain"),
                onDismiss = {},
                onStage = { _, _ -> true },
            )
        }
        val short = state.shortNpub(account.accountIdHex)
        composeRule.onAllNodesWithText(short, useUnmergedTree = true).assertCountEquals(1)
        composeRule.onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG).captureRoboImage("src/test/snapshots/$file")
    }

    private companion object {
        const val KEY = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    }
}
