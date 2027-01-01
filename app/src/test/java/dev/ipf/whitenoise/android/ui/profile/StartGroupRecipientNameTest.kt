package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.ui.chats.newchat.restoredRecipients
import dev.ipf.whitenoise.android.ui.chats.newchat.savedRecipient
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Start group can show a sender hint before the profile arrives, but a saved draft cannot claim it as a name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class StartGroupRecipientNameTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = DirectChatPeersFixture(stored = emptyMap())
    private var conversation: ConversationController? = null
    private var selected: RecipientSearch.Candidate? = null

    /** Installs a sender name with no stored profile. */
    @Before
    fun recordSenderHint() {
        fixture.state.profiles.recordNotificationDisplayNameHint(KNOWN, HINT)
    }

    @After
    fun close() {
        conversation?.onCleared()
        fixture.close()
    }

    /** A profile opened for the sender keeps that hint out of the saved selection. */
    @Test
    fun startingFromAProfileDoesNotSaveTheNotificationName() {
        show {
            ProfileSheet(
                appState = fixture.state,
                npub = KNOWN,
                onOpenGroup = { _, _ -> },
                onStartGroup = { selected = it },
                onDismiss = {},
            )
        }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
        assertSavedNameIsFallback()
    }

    /** A direct chat's Start group action keeps its peer's hint out of the saved selection. */
    @Test
    fun startingFromDirectChatDetailsDoesNotSaveTheNotificationName() {
        val direct =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(OLDER).copy(name = ""),
                initialMemberSnapshot = GroupMemberSnapshot(roster(KNOWN)),
                accountRefOverride = ACCOUNT_REF,
                groupRosterReader = { _, _ -> error("members are known") },
            ).also { conversation = it }
        show {
            GroupDetailsScreen(
                appState = fixture.state,
                controller = direct,
                onBack = {},
                onLeft = {},
                onStartGroupWithPeer = { selected = it },
            )
        }
        composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.start_group").performScrollTo().performClick()
        assertSavedNameIsFallback()
    }

    private fun show(content: @Composable () -> Unit) = fixture.show(composeRule) { WhiteNoiseTheme { content() } }

    private fun assertSavedNameIsFallback() {
        composeRule.runOnIdle {
            val recipient = checkNotNull(selected)
            assertEquals(KNOWN, recipient.accountIdHex)
            assertEquals(HINT, recipient.displayName)
            val restored = restoredRecipients(savedRecipient(recipient)).single()
            assertEquals(recipient.npub, restored.displayName)
            assertFalse(restored.displayNameIsRealName)
        }
    }

    private companion object {
        const val HINT = "Name from notification"
    }
}
