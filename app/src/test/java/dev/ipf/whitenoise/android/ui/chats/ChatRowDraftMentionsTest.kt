package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.warmNostrEntityAccountIdsBlocking
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for #5662: pending draft mention previews show a neutral `@…` placeholder instead
 * of a raw `@npub1` prefix, and immediately use a cached contact display name when already warm.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatRowDraftMentionsTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Pending-parse helper never exposes `@npub1`, preserves prose, and uses cached names directly. */
    @Test
    fun pendingDraftMentionTextReplacesUnresolvedWithEllipsisAndUsesCachedNames() {
        val text = "Hey @$ALICE_NPUB and @$BOB_NPUB, ready?"
        val cold = pendingChatDraftMentionText(text, firstPickerMentionStart(text)) { null }
        assertEquals("Hey @\u2026 and @\u2026, ready?", cold)
        assertFalse("cold pending preview must not expose @npub1", cold.contains(PICKER_MENTION_PREFIX))

        val partialCache =
            pendingChatDraftMentionText(text, firstPickerMentionStart(text)) { npub ->
                if (npub == ALICE_NPUB) "Alice" else null
            }
        assertEquals("Hey @Alice and @\u2026, ready?", partialCache)
        assertFalse("partial-cache preview must not expose @npub1", partialCache.contains(PICKER_MENTION_PREFIX))

        val leading = "@$ALICE_NPUB ping"
        assertEquals("@\u2026 ping", pendingChatDraftMentionText(leading, firstPickerMentionStart(leading)) { null })
    }

    /** First frame on cold start shows `@…` (never `@npub1`), then updates to `@Alice` once parsed (#5662). */
    @Test
    fun rememberChatDraftMentionTextShowsNeutralPlaceholderWhilePendingThenResolvedName() {
        val releaseDecode = CountDownLatch(1)
        val appState = createAppState(releaseDecode)
        appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation("Alice", null))
        val observed = mutableListOf<String?>()
        val draftText = "Hey @$ALICE_NPUB lunch?"

        composeRule.setContent {
            observed += rememberChatDraftMentionText(draftText, appState, ACCOUNT_REF)
        }
        composeRule.runOnIdle {
            assertTrue("expected initial frame emission", observed.isNotEmpty())
            assertEquals("Hey @\u2026 lunch?", observed.first())
            assertTrue(
                "no pending frame may expose @npub1: $observed",
                observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
            )
        }

        releaseDecode.countDown()
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Hey @Alice lunch?" }
        assertTrue(
            "no emitted frame may expose @npub1: $observed",
            observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
        )
    }

    /** When both npub decoding and profile presentation are already cached, frame 1 renders `@Alice` directly. */
    @Test
    fun rememberChatDraftMentionTextUsesCachedNameImmediatelyOnFirstFrame() {
        val appState = createAppState(releaseDecode = null)
        appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation("Alice", null))
        // Pre-warm the entity cache off-main before mounting composition.
        runBlocking { appState.warmNostrEntityAccountIdsBlocking(listOf(ALICE_NPUB)) }
        val observed = mutableListOf<String?>()
        val draftText = "Hey @$ALICE_NPUB lunch?"

        composeRule.setContent {
            observed += rememberChatDraftMentionText(draftText, appState, ACCOUNT_REF)
        }
        composeRule.runOnIdle {
            assertTrue("expected initial frame emission", observed.isNotEmpty())
            assertEquals("warm cache should render resolved name on frame 1", "Hey @Alice lunch?", observed.first())
            assertTrue(
                "no emitted frame may expose @npub1: $observed",
                observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
            )
        }
    }

    /** Builds a minimal [WhiteNoiseAppState] backed by a controllable `accountIdHex` runtime stub. */
    private fun createAppState(releaseDecode: CountDownLatch?): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "accountIdHex" -> {
                        releaseDecode?.await(5, TimeUnit.SECONDS)
                        when (args?.firstOrNull()) {
                            ALICE_NPUB -> ALICE_HEX
                            BOB_NPUB -> BOB_HEX
                            else -> error("unexpected accountIdHex(${args?.firstOrNull()})")
                        }
                    }
                    else -> error("unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("draft-mentions-test", runtime),
        )
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val ALICE_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val ALICE_HEX = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        const val BOB_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqsutm29e"
        const val BOB_HEX = "0000000000000000000000000000000000000000000000000000000000000001"
    }
}
