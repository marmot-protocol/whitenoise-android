package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** Proves which MarmotKit call the production source makes, with a recording native client. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class RecipientSearchSourceTest {
    @get:Rule val composeRule = createComposeRule()

    /** Typing reads MDK's on-device directory; only the tap opens the relay and ranking-service search. */
    @Test fun typingUsesTheCachedCallAndTheTapUsesTheNetworkCall() {
        val calls = CopyOnWriteArrayList<String>()
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                val name = method.name.substringBefore('-')
                if (name.startsWith("search")) calls += "$name:${args[1]}"
                when (name) {
                    "searchCachedUsers" -> listOf(searchRow("a1".repeat(32), "Alice"))
                    "accountFollows" -> emptyList<String>()
                    "toString" -> "RecordingNative"
                    "hashCode" -> 1
                    "equals" -> false
                    else -> error("Unexpected native call $name")
                }
            } as MarmotInterface
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(testAccount("first", "a".repeat(64))),
                activeAccountRef = "first",
                profileReader = { null },
                profileDisplayNameReader = { null },
                profileRefreshRequest = {},
                initialMarmotRuntime = AppMarmotRuntime("recipient-search-source-test", native),
                marmotIoDispatcher = Dispatchers.IO,
                marmotTransferDispatcher = Dispatchers.IO,
            )
        composeRule.setContent { WhiteNoiseTheme { NewMessageScreen(state, {}, {}, { _, _ -> }) } }
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Al")
        await("people.lookup.directory")
        composeRule.onNodeWithText("Alice").assertExists()
        assertEquals(listOf("searchCachedUsers:Al"), calls.toList())
        composeRule.onNodeWithTag("people.lookup.directory").performClick()
        await("people.retry")
        assertEquals(listOf("searchCachedUsers:Al", "searchUsers:Al"), calls.toList())
    }

    /** Waits until the element with [tag] is on screen. */
    private fun await(tag: String) {
        composeRule.waitUntil(5_000L) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }
}
