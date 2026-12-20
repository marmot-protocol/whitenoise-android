package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NostrEntityAccountIdCache
import dev.ipf.whitenoise.android.state.NostrEntityAccountIdLookup
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.warmDraftMentionDisplayNameOrNull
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for #5662: no draft preview frame exposes `@npub1` across pending parse, post-decode
 * profile hydration, permanent misses, identity-shaped nicknames, cut/truncated mentions, or account switches,
 * while warm caches render resolved names on frame 1 without scheduling side-effect warms during composition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatRowDraftMentionsTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Label and pending helpers never expose `@npub1`, sanitize key-shaped names, and handle truncation. */
    @Test
    fun draftLabelPendingAndTruncationHelpersNeverExposeRawNpub() {
        val text = "Hey @$ALICE_NPUB and @$BOB_NPUB, ready?"
        val cold = pendingChatDraftMentionText(text, firstPickerMentionStart(text)) { null }
        assertEquals("Hey @\u2026 and @\u2026, ready?", cold)
        assertFalse(cold.contains(PICKER_MENTION_PREFIX))

        val partial =
            pendingChatDraftMentionText(text, firstPickerMentionStart(text)) { npub ->
                if (npub == ALICE_NPUB) "Alice" else null
            }
        assertEquals("Hey @Alice and @\u2026, ready?", partial)

        val badNames =
            listOf(
                null,
                "",
                "   ",
                "@",
                " @@ ",
                ALICE_NPUB,
                "@$ALICE_NPUB",
                "@ @$ALICE_NPUB",
                "Alice @$ALICE_NPUB",
                "Bob nprofile1abc",
                ALICE_HEX,
                ALICE_HEX.uppercase(),
                "npub1short",
                "nprofile1abc",
            )
        for (badName in badNames) {
            assertEquals("@\u2026", chatDraftMentionLabel(ALICE_NPUB, badName))
        }
        assertEquals("@Alice", chatDraftMentionLabel(ALICE_NPUB, " @Alice "))

        assertEquals("Hi @\u2026", sanitizeTruncatedDraftMentionText("Hi @npub1", textTruncated = true))
        assertEquals("@\u2026", sanitizeTruncatedDraftMentionText("@npub1", textTruncated = true))
        assertEquals("Hi @npub1", sanitizeTruncatedDraftMentionText("Hi @npub1", textTruncated = false))
        assertEquals("email@npub1", sanitizeTruncatedDraftMentionText("email@npub1", textTruncated = true))
    }

    /** Cold start delays decode and profile hydration independently and never exposes `@npub1` on any frame (#5662). */
    @Test
    fun rememberChatDraftMentionTextNeverShowsRawNpubAcrossDecodeAndProfileHydration() {
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val decodeFinished = CountDownLatch(1)
        val profileRequested = CountDownLatch(1)
        val decodeCalls = AtomicInteger(0)
        val appState = createAppState(releaseDecode, decodeStarted, decodeFinished, profileRequested, decodeCalls)
        val observed = mutableListOf<String?>()
        val draftText = "Hey @$ALICE_NPUB lunch?"

        composeRule.setContent {
            observed += rememberChatDraftMentionText(draftText, appState, ACCOUNT_A)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { decodeStarted.count == 0L }
        composeRule.runOnIdle {
            assertEquals("Hey @\u2026 lunch?", observed.first())
            assertTrue(
                "frame 1 must not expose @npub1: $observed",
                observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
            )
        }

        // Release npub decoding BEFORE profile presentation exists; wait until parsed mentions trigger
        // `requestProfiles` so we assert the true post-decode / pre-hydration frame stays `@…`.
        releaseDecode.countDown()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            decodeFinished.count == 0L && profileRequested.count == 0L
        }
        composeRule.waitForIdle()
        assertEquals("Hey @\u2026 lunch?", observed.last())
        assertTrue(
            "decoded-before-hydration frame must not expose @npub1: $observed",
            observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
        )

        // Permanent profile miss (empty profile presentation) also stays `@…`.
        composeRule.runOnIdle {
            appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation(null, null))
            appState.profiles.revisions.bump(ALICE_HEX)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertEquals("Hey @\u2026 lunch?", observed.last())

        // Once profile display name arrives, preview updates to `@Alice`.
        composeRule.runOnIdle {
            appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation("Alice", null))
            appState.profiles.revisions.bump(ALICE_HEX)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Hey @Alice lunch?" }
        assertTrue(
            "no emitted frame may expose @npub1: $observed",
            observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
        )
        assertEquals("pending composition must not trigger duplicate warm decodes", 1, decodeCalls.get())
    }

    /** Warm caches render the resolved name directly on frame 1 without a placeholder flash (#5662). */
    @Test
    fun rememberChatDraftMentionTextUsesCachedNameImmediatelyOnFirstFrame() {
        val appState = createAppState(releaseDecode = null)
        appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation("Alice", null))
        runBlocking { appState.warmNostrEntityAccountIdsBlocking(listOf(ALICE_NPUB)) }
        val observed = mutableListOf<String?>()
        val draftText = "Hey @$ALICE_NPUB lunch?"

        composeRule.setContent {
            observed += rememberChatDraftMentionText(draftText, appState, ACCOUNT_A)
        }
        composeRule.runOnIdle {
            assertEquals("Hey @Alice lunch?", observed.first())
            assertTrue(observed.none { it?.contains(PICKER_MENTION_PREFIX) == true })
        }
    }

    /** Account switches, truncated trailing `@npub1`, and ordinary non-mention prose behave cleanly (#5662). */
    @Test
    fun rememberChatDraftMentionTextHandlesAccountSwitchTruncationAndNonBoundaryText() {
        val appState = createAppState(releaseDecode = null)
        runBlocking { appState.warmNostrEntityAccountIdsBlocking(listOf(ALICE_NPUB)) }
        appState.setContactNickname(ALICE_HEX, "Ally")
        val accountState = mutableStateOf<String?>(ACCOUNT_A)
        val observed = mutableListOf<String?>()
        val truncatedObserved = mutableListOf<String?>()
        val plainObserved = mutableListOf<String?>()

        composeRule.setContent {
            observed += rememberChatDraftMentionText("Ping @$ALICE_NPUB!", appState, accountState.value)
            truncatedObserved +=
                rememberChatDraftMentionText("Long draft @npub1", appState, accountState.value, textTruncated = true)
            plainObserved += rememberChatDraftMentionText("email@npub1qqqq", appState, accountState.value)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Ping @Ally!" }
        assertEquals("Long draft @\u2026", truncatedObserved.last())
        assertEquals("email@npub1qqqq", plainObserved.last())

        // Switch to account B which has neither nickname nor public profile -> neutral `@…`, never `@npub1`.
        composeRule.runOnIdle {
            accountState.value = ACCOUNT_B
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Ping @\u2026!" }
        assertTrue(
            "account switch must never expose @npub1: $observed",
            observed.none { it?.contains(PICKER_MENTION_PREFIX) == true },
        )
    }

    /** Pending warm reads do not mutate LRU order or schedule decodes, and invalid nicknames fall back safely. */
    @Test
    fun pendingWarmReadsAreNonMutatingAndIdentityNicknamesFallBackToPublicProfile() {
        val cache = NostrEntityAccountIdCache(maxEntries = 2)
        cache.put("a", "1", rememberMisses = false)
        cache.put("b", "2", rememberMisses = false)
        assertEquals("1", cache.peekNonNull("a"))
        cache.put("c", "3", rememberMisses = false)
        assertEquals("peekNonNull must not promote LRU order", NostrEntityAccountIdLookup.Miss, cache.lookup("a"))
        assertEquals(null, cache.peekNonNull("a"))
        assertEquals("2", cache.peekNonNull("b"))
        assertEquals("3", cache.peekNonNull("c"))

        val coldDecodeCalls = AtomicInteger(0)
        val coldAppState = createAppState(releaseDecode = null, decodeCalls = coldDecodeCalls)
        assertEquals(null, coldAppState.warmDraftMentionDisplayNameOrNull(ACCOUNT_A, ALICE_NPUB))
        assertEquals("warm pending read must never schedule or run decodes", 0, coldDecodeCalls.get())

        val appState = createAppState(releaseDecode = null)
        runBlocking { appState.warmNostrEntityAccountIdsBlocking(listOf(ALICE_NPUB)) }
        appState.setContactNickname(ALICE_HEX, "Alice @$ALICE_NPUB")
        appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation("Alice", null))
        val observed = mutableListOf<String?>()
        composeRule.setContent {
            observed += rememberChatDraftMentionText("Hi @$ALICE_NPUB!", appState, ACCOUNT_A)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Hi @Alice!" }
        assertEquals("Hi @Alice!", observed.first())
        assertTrue(observed.none { it?.contains(PICKER_MENTION_PREFIX) == true })

        // When both nickname and public profile are identity-shaped, preview stays `@…`.
        composeRule.runOnIdle {
            appState.profiles.seedPresentationForTest(ALICE_HEX, ProfilePresentation(ALICE_HEX, null))
            appState.profiles.revisions.bump(ALICE_HEX)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observed.lastOrNull() == "Hi @\u2026!" }
        assertTrue(observed.none { it?.contains(ALICE_HEX, ignoreCase = true) == true })
    }

    /** Builds a minimal [WhiteNoiseAppState] backed by a controllable `accountIdHex` runtime stub. */
    private fun createAppState(
        releaseDecode: CountDownLatch?,
        decodeStarted: CountDownLatch? = null,
        decodeFinished: CountDownLatch? = null,
        profileRequested: CountDownLatch? = null,
        decodeCalls: AtomicInteger = AtomicInteger(0),
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "accountIdHex" -> {
                        decodeCalls.incrementAndGet()
                        decodeStarted?.countDown()
                        releaseDecode?.await(5, TimeUnit.SECONDS)
                        val result =
                            when (args?.firstOrNull()) {
                                ALICE_NPUB -> ALICE_HEX
                                BOB_NPUB -> BOB_HEX
                                else -> error("unexpected accountIdHex(${args?.firstOrNull()})")
                            }
                        decodeFinished?.countDown()
                        result
                    }
                    else -> error("unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            profileReader = { id ->
                if (id == ALICE_HEX) profileRequested?.countDown()
                null
            },
            accounts = listOf(accountSummary(ACCOUNT_A, "a".repeat(64)), accountSummary(ACCOUNT_B, "b".repeat(64))),
            activeAccountRef = ACCOUNT_A,
            initialMarmotRuntime = AppMarmotRuntime("draft-mentions-test", runtime),
        )
    }

    /** Creates a minimal signed-in account summary so per-account nicknames resolve cleanly. */
    private fun accountSummary(
        label: String,
        accountIdHex: String,
    ): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = accountIdHex,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val ALICE_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val ALICE_HEX = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        const val BOB_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqsutm29e"
        const val BOB_HEX = "0000000000000000000000000000000000000000000000000000000000000001"
    }
}
