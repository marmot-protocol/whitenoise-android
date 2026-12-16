package dev.ipf.whitenoise.android.ui.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountSwitchProfileSeed
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ShareSenderIdentityTest {
    @get:Rule val composeRule = createComposeRule()

    /** A compact sender with a name needs no native key lookup on a cold cache. */
    @Test fun namedCompactSenderDoesNotReadNativeKey() {
        val account = testAccount("Mira", "a".repeat(64))
        var reads = 0
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(account),
                activeAccountRef = account.label,
                profileReader = { null },
                profileDisplayNameReader = { null },
                marmotAccessObserver = { reads++ },
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatPickerSendingAccountRow(
                    state,
                    account,
                    multipleAccounts = false,
                    onOpenSelector = {},
                    compact = true,
                )
            }
        }
        composeRule.onNodeWithText("Mira", useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, reads) }
    }

    /** The full sender row has one copyable fallback key. */
    @Test fun unnamedFull() = assertSender(named = false, compact = false)

    /** The compact sender still exposes the fallback key for copying. */
    @Test fun unnamedCompact() = assertSender(named = false, compact = true)

    /** The full sender row keeps a named account’s key available for copying. */
    @Test fun namedFull() = assertSender(named = true, compact = false)

    /** The compact sender shows only the account name when present. */
    @Test fun namedCompact() = assertSender(named = true, compact = true)

    /** A published name matching the sender’s own key stays copyable without a second label. */
    @Test fun compactPublishedKeyIsCopyable() = assertSender(named = true, compact = true, publishKey = true)

    /** A cache miss restores the title's copy action off the UI thread without opening the account selector. */
    @Test fun coldCompactPublishedKeyIsCopyable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        val account = testAccount("Mira", "a".repeat(64))
        val key = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val title = IdentityFormatter.short(key, prefix = 10, suffix = 8)
        val reads = AtomicInteger()
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(account),
                activeAccountRef = account.label,
                profileReader = { null },
                profileDisplayNameReader = { null },
                npubPresentationReader = { hex ->
                    check(Looper.myLooper() != Looper.getMainLooper())
                    reads.incrementAndGet()
                    key.takeIf { hex == account.accountIdHex }
                },
            )
        // An absent avatar would request a profile refresh that could populate the key cache on its own.
        val avatar = "https://example.invalid/sender.png"
        val sender = profile(title).copy(picture = avatar)
        state.applyAccountSwitchProfileSeed(accountSwitchProfileSeed(account.accountIdHex, sender, null))
        assertEquals(title, state.networkDisplayNameOrNull(account.accountIdHex))
        assertEquals(avatar, state.profiles.cachedAvatarUrl(account.accountIdHex))
        assertNull(state.profiles.npubs.get(account.accountIdHex))
        var opened = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatPickerSendingAccountRow(state, account, true, { opened++ }, compact = true)
            }
        }
        val copy = hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(copy, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(copy, useUnmergedTree = true).performTouchInput { click(center) }
        composeRule.runOnIdle {
            assertEquals(
                key,
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
            assertNull(state.profiles.npubs.get(account.accountIdHex))
            assertEquals(1, reads.get())
            assertEquals(0, opened)
        }
    }

    /** Checks the visible sender identity and the full key copied by tapping its short form. */
    private fun assertSender(
        named: Boolean,
        compact: Boolean,
        publishKey: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        val key = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val account = testAccount(if (named) "Mira" else key, "a".repeat(64))
        val state = emptyAppState(accounts = listOf(account), activeAccountRef = account.label)
        state.profiles.npubs.put(account.accountIdHex, key)
        val short = state.shortNpub(account.accountIdHex)
        if (publishKey) {
            state.applyAccountSwitchProfileSeed(accountSwitchProfileSeed(account.accountIdHex, profile(short), null))
            assertEquals(short, state.networkDisplayNameOrNull(account.accountIdHex))
        }
        val title = if (named && !publishKey) "Mira" else short
        var opened = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatPickerSendingAccountRow(
                    state,
                    account,
                    multipleAccounts = true,
                    onOpenSelector = { opened++ },
                    compact = compact,
                )
            }
        }
        composeRule.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed()
        if (compact) {
            val label = context.getString(R.string.share_sending_as_value, title)
            composeRule.onNodeWithContentDescription(label, useUnmergedTree = true).assertExists()
        }
        if (compact && named && !publishKey) {
            composeRule.onNodeWithText(short, useUnmergedTree = true).assertDoesNotExist()
        } else {
            composeRule.onAllNodesWithText(short, useUnmergedTree = true).assertCountEquals(1)
            composeRule.onNodeWithText(short, useUnmergedTree = true).performTouchInput { click(center) }
            composeRule.runOnIdle {
                val copied =
                    clipboard.primaryClip
                        ?.getItemAt(0)
                        ?.text
                        ?.toString()
                assertEquals(key, copied)
                assertEquals(0, opened)
            }
        }
        // A center tap can hit the copyable key. Tap the account chevron itself to open the selector.
        val selector = context.getString(R.string.share_choose_sending_account)
        composeRule.onNodeWithContentDescription(selector, useUnmergedTree = true).performTouchInput { click(center) }
        composeRule.runOnIdle { assertEquals(1, opened) }
    }
}
