package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.EmojiData
import dev.ipf.whitenoise.android.ui.EmojiEntry
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.rememberSearchChats
import dev.ipf.whitenoise.android.ui.conversation.searchConversationHistoryMatches
import dev.ipf.whitenoise.android.ui.hasEmojiInlineContent
import dev.ipf.whitenoise.android.ui.rememberTimestampRevision
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.normalizeSettingsQuery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic UI, search, emoji, draft, and broadcast-receiver invariants backing human-visible
 * latency reductions. Every concurrency check uses barriers rather than wall-clock sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class HumanSnappinessUiInvariantsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context: Application = RuntimeEnvironment.getApplication()

    /** Verifies draft-store account snapshots return exact timestamps without cross-account leakage. */
    @Test
    fun draftStoreSnapshotReturnsExactAccountEntries() {
        val store = DraftStore.forContext(context)
        assertTrue(store.draftedAtSecondsSnapshot("acct-1").isEmpty())
        store.set("acct-1", GROUP_A, TextFieldValue("draft a"))
        store.set("acct-2", GROUP_A, TextFieldValue("draft b"))
        val snapshot = store.draftedAtSecondsSnapshot("acct-1")
        assertEquals(setOf(GROUP_A), snapshot.keys)
        assertEquals(store.draftedAtSecondsFor("acct-1", GROUP_A), snapshot[GROUP_A])
    }

    /** Verifies plain strings skip shortcode scanning and built-in inline content stays cached. */
    @Test
    fun emojiShortcodesReusePlainStringsAndBuiltinInlineContent() {
        val plain = AnnotatedString("Plain text without colons")
        assertSame(plain, EmojiShortcodes.annotate(plain))
        assertFalse(hasEmojiInlineContent(plain))

        val withEmoji = EmojiShortcodes.annotate(AnnotatedString("Hello :marmot:"))
        assertTrue(hasEmojiInlineContent(withEmoji))

        var first: Map<String, *>? = null
        var second: Map<String, *>? = null
        composeRule.setUiOtherContent {
            first = EmojiShortcodes.content(ReceivedEmoji.None)
            second = EmojiShortcodes.content(ReceivedEmoji.None)
        }
        composeRule.waitForIdle()
        assertNotNull(first)
        assertSame(first, second)
    }

    /** Verifies twenty timestamp rows share one broadcast receiver and unregister when all dispose. */
    @Test
    fun sharedTimestampClockRegistersOnceAcrossTwentyLeavesAndUnregistersOnDispose() {
        val registrations = AtomicInteger(0)
        val unregistrations = AtomicInteger(0)
        val countingContext =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun registerReceiver(
                    receiver: BroadcastReceiver?,
                    filter: IntentFilter?,
                ): Intent? {
                    registrations.incrementAndGet()
                    return super.registerReceiver(receiver, filter)
                }

                override fun registerReceiver(
                    receiver: BroadcastReceiver?,
                    filter: IntentFilter?,
                    flags: Int,
                ): Intent? {
                    registrations.incrementAndGet()
                    return super.registerReceiver(receiver, filter, flags)
                }

                override fun registerReceiver(
                    receiver: BroadcastReceiver?,
                    filter: IntentFilter?,
                    broadcastPermission: String?,
                    scheduler: Handler?,
                ): Intent? {
                    registrations.incrementAndGet()
                    return super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
                }

                override fun registerReceiver(
                    receiver: BroadcastReceiver?,
                    filter: IntentFilter?,
                    broadcastPermission: String?,
                    scheduler: Handler?,
                    flags: Int,
                ): Intent? {
                    registrations.incrementAndGet()
                    return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
                }

                override fun unregisterReceiver(receiver: BroadcastReceiver?) {
                    unregistrations.incrementAndGet()
                    super.unregisterReceiver(receiver)
                }
            }
        val mounted = mutableStateOf(true)
        val ts = listOf(MarkdownInlineFfi.Timestamp(1_700_000_000L, MarkdownTimestampStyleFfi.SHORT_DATE_TIME))
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalContext provides countingContext) {
                if (mounted.value) {
                    repeat(20) { rememberTimestampRevision(ts) }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, registrations.get())
        assertEquals(0, unregistrations.get())

        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        assertEquals(1, unregistrations.get())
    }

    /** Verifies conversation history filtering and sorting execute off the calling UI thread. */
    @Test
    fun historySearchOffloadsFilteringOffCallerThread() =
        runBlocking {
            val callerThreadId = Thread.currentThread().id
            val pageReaderThreadId = AtomicInteger(-1)
            val appState =
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                )
            val record =
                StateRecords.timelineRecord(
                    messageIdHex = "01".repeat(32),
                    groupIdHex = GROUP_A,
                    timelineAt = 1_700_000_000uL,
                    receivedAt = 1_700_000_000uL,
                    reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                    plaintext = "Target milestone phrase",
                )
            val matches =
                searchConversationHistoryMatches(
                    appState = appState,
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_A,
                    query = "milestone",
                    readPage = { _, _ ->
                        pageReaderThreadId.set(Thread.currentThread().id.toInt())
                        TimelinePageFfi(listOf(record), hasMoreBefore = false, hasMoreAfter = false)
                    },
                )
            assertEquals(1, matches?.size)
            assertTrue(
                "history search must run off the caller thread",
                pageReaderThreadId.get().toLong() != callerThreadId,
            )
        }

    /** Verifies off-window attachment search resolves independent chats concurrently. */
    @Test
    fun offWindowSearchChatsResolveConcurrently() {
        val bothEntered = CountDownLatch(2)
        val overlapped = AtomicBoolean(false)
        val outsideIds = setOf("aa".repeat(32), "bb".repeat(32))
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
            )
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("unused") },
                openChats = { _, _ -> error("unused") },
                presentedRowByGroup = { _, gid ->
                    withContext(Dispatchers.IO) {
                        bothEntered.countDown()
                        if (bothEntered.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                    }
                    presentedRow(gid)
                },
            )
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        var resolvedCount = 0
        composeRule.setUiOtherContent {
            resolvedCount = rememberSearchChats(controller, outsideIds).size
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) { resolvedCount == outsideIds.size }
        composeRule.runOnIdle { controller.onCleared() }
        assertTrue("off-window search chat lookups must execute concurrently", overlapped.get())
    }

    /** Verifies off-window attachment search streams fast chat matches before slow siblings finish. */
    @Test
    fun offWindowSearchChatsPublishFastMatchesBeforeSlowSiblingCompletes() {
        val fastId = "aa".repeat(32)
        val slowId = "bb".repeat(32)
        val releaseSlow = CompletableDeferred<Unit>()
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
            )
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("unused") },
                openChats = { _, _ -> error("unused") },
                presentedRowByGroup = { _, gid ->
                    if (gid == slowId) releaseSlow.await()
                    presentedRow(gid)
                },
            )
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        var resolvedIds = emptySet<String>()
        composeRule.setUiOtherContent {
            resolvedIds = rememberSearchChats(controller, setOf(fastId, slowId)).map { it.group.groupIdHex }.toSet()
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) { fastId in resolvedIds }
        assertFalse("slow sibling should still be pending when fast match publishes", slowId in resolvedIds)
        releaseSlow.complete(Unit)
        composeRule.waitUntil(timeoutMillis = 5_000L) { slowId in resolvedIds }
        composeRule.runOnIdle { controller.onCleared() }
    }

    /** Verifies emoji data caches localized lists per locale and installed pickers cache artwork reads. */
    @Test
    fun emojiDataCachesPerLocaleAndInstalledPickerCachesArtwork() =
        runBlocking {
            val first = EmojiData.load(context)
            val second = EmojiData.load(context)
            assertTrue(first.isNotEmpty())
            assertSame(first, second)
            assertSame(first, EmojiData.cachedOrNull(context))

            val synthetic =
                listOf(
                    EmojiEntry("a", "cat", 2, listOf("feline")),
                    EmojiEntry("b", "cat face", 2, listOf("kitty")),
                    EmojiEntry("c", "pet", 2, listOf("cat")),
                    EmojiEntry("d", "paw", 2, listOf("catnip")),
                    EmojiEntry("e", "wildcat", 2, listOf("animal")),
                    EmojiEntry("f", "meow", 2, listOf("wildcat")),
                )
            assertEquals(listOf("a", "b", "c", "d", "e", "f"), EmojiData.search(synthetic, "cat").map { it.emoji })

            val reads = AtomicInteger(0)
            val entry = installedEmojiFixture(":marmot_custom:", "set-1").copy(sha256 = "ab".repeat(32))
            val art = EmojiArt.Bundled(R.drawable.builtin_emoji_marmot)
            val picker =
                InstalledEmojiPicker(mapOf(entry.shortcode to entry)) { _ ->
                    reads.incrementAndGet()
                    art
                }
            assertSame(art, picker.artwork(entry))
            assertSame(art, picker.cachedArtwork(entry))
            assertSame(art, picker.artwork(entry))
            assertEquals(1, reads.get())

            // Entries without a content digest must bypass the cache so replacement artwork is never stale.
            val unhashed = installedEmojiFixture(":marmot_unhashed:", "set-1").copy(sha256 = "")
            val unhashedReads = AtomicInteger(0)
            val art1 = EmojiArt.Bundled(R.drawable.builtin_emoji_marmot)
            val art2 = EmojiArt.Bundled(R.drawable.builtin_emoji_wn)
            val unhashedPicker =
                InstalledEmojiPicker(mapOf(unhashed.shortcode to unhashed)) { _ ->
                    if (unhashedReads.incrementAndGet() == 1) art1 else art2
                }
            assertSame(art1, unhashedPicker.artwork(unhashed))
            assertNull(unhashedPicker.cachedArtwork(unhashed))
            assertSame(art2, unhashedPicker.artwork(unhashed))
            assertEquals(2, unhashedReads.get())
        }

    /** Verifies recipient and settings search normalization preserves ASCII and Unicode folding order. */
    @Test
    fun recipientAndSettingsSearchPreserveFoldingAcrossAsciiAndUnicode() {
        assertEquals("notification sound & alerts", normalizeSettingsQuery("  Notification   Sound   &   Alerts  "))
        assertEquals("cafe resume", normalizeSettingsQuery("  Café   Résumé  "))
        assertEquals("κωδικος", normalizeSettingsQuery("ΚΩΔΙΚΟΣ"))
        assertEquals(normalizeSettingsQuery("Κωδικός"), normalizeSettingsQuery("ΚΩΔΙΚΟΣ"))
        // Spacing marks (\p{Mc}), enclosing marks (\p{Me}), and boundary combining marks must match \p{M}+.
        assertEquals("\u0915", normalizeSettingsQuery("\u0915\u093e"))
        assertEquals("a", normalizeSettingsQuery("A\u20dd"))
        assertEquals("wi-fi", normalizeSettingsQuery("\u0301  Wi-Fi"))

        val candidates =
            listOf(
                RecipientSearch.Candidate("22".repeat(32), "Café Alice", "npub1alice"),
                RecipientSearch.Candidate("33".repeat(32), "Bob Builder", "npub1bob"),
            )
        val cafeMatches = RecipientSearch.browse("cafe", candidates, SELF_HEX).map { it.accountIdHex }
        val bobMatches = RecipientSearch.browse("bob", candidates, SELF_HEX).map { it.accountIdHex }
        assertEquals(listOf("22".repeat(32)), cafeMatches)
        assertEquals(listOf("33".repeat(32)), bobMatches)
    }

    private companion object {
        const val ACCOUNT_REF = "acct-1"
        val SELF_HEX = "11".repeat(32)
        val GROUP_A = "aa".repeat(32)
    }
}
