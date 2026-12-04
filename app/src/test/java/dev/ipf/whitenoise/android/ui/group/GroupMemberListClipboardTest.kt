package dev.ipf.whitenoise.android.ui.group

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.ConversationOpenContext
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.navigation.ShellChatDetailsSubScreens
import dev.ipf.whitenoise.android.ui.navigation.ShellNavEvent
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMemberListClipboardTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun changingChatsPreventsTheRetainedScreenFromCopying() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val holder = MainShellStateHolder(appState(context), SavedStateHandle())
        val subScreens = ShellChatDetailsSubScreens(holder, "account", "first")
        val destination = ChatDetailsDestination.GroupInfo
        val buildStarted = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()

        holder.shellNavigator.dispatch(openChat("first"))
        subScreens.open(destination)
        assertEquals(destination, subScreens.current)
        clipboard.setPrimaryClip(ClipData.newPlainText("existing", "Keep this"))
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupInfoScreen(
                    groupIdHex = "first",
                    nostrGroupIdHex = "nostr",
                    memberCount = 2,
                    buildMemberList = {
                        buildStarted.complete(Unit)
                        result.await()
                    },
                    onBack = subScreens::close,
                    canCopyMemberList = { subScreens.isActive(destination) },
                )
            }
        }

        val copy = composeRule.onNodeWithTag(GROUP_INFO_COPY_MEMBER_LIST_TAG)
        copy.performClick()
        composeRule.waitUntil { buildStarted.isCompleted }
        copy.assertIsNotEnabled()
        composeRule.runOnIdle {
            holder.shellNavigator.dispatch(openChat("second"))
            // The outgoing tools can still be shown while the new conversation takes ownership.
            assertEquals(destination, subScreens.current)
            result.complete("First chat\n\nAlice\nnpub1alice\n")
        }
        copy.assertIsEnabled()
        val copiedText =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        assertEquals("Keep this", copiedText)
    }

    private fun openChat(id: String) =
        ShellNavEvent.OpenConversation(
            ShellRoute.Conversation("account", id, ConversationOpenContext()),
        )

    private fun appState(context: Context) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(EmptyDraftPersistence),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )

    private object EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}
