package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for #5399: Compose/UI identity display readers never cross UniFFI or call `runBlocking`
 * synchronously on cache misses, coalesce and fence off-main warms behind [WhiteNoiseAppState.profileCacheLifetime],
 * avoid semaphore deadlocks and consumer-cancellation poisoning, bump narrow Compose revisions independently,
 * and pre-warm member npubs and mention account IDs off Main.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MainThreadNpubCacheCoverageTest {
    /** Verifies cold UI display readers never call FFI on Main, coalesce warms, and invalidate both revisions. */
    @Test
    fun displayReadersTriggerZeroSyncFfiOnColdCacheCoalesceOffMainWarmAndRecompose() =
        runMainThreadTest {
            val npubCalls = AtomicInteger()
            val entityCalls = AtomicInteger()
            val syncMainViolations = AtomicInteger()
            val releaseWarms = CountDownLatch(1)
            val npubDone = CountDownLatch(1)
            val entityDone = CountDownLatch(1)
            val runtime =
                threadAssertingRuntime(
                    syncMainViolations = syncMainViolations,
                    onNpub = { hex ->
                        assertTrue(releaseWarms.await(5, TimeUnit.SECONDS))
                        npubCalls.incrementAndGet()
                        npubDone.countDown()
                        PEER_NPUB.takeIf { hex == PEER_HEX } ?: error("unexpected npub($hex)")
                    },
                    onAccountIdHex = { ref ->
                        assertTrue(releaseWarms.await(5, TimeUnit.SECONDS))
                        entityCalls.incrementAndGet()
                        entityDone.countDown()
                        MENTION_HEX.takeIf { ref == MENTION_NPUB } ?: error("unexpected accountIdHex($ref)")
                    },
                )
            val appState = createAppState(runtime = runtime)
            appState.profiles.seedPresentationForTest(MENTION_HEX, ProfilePresentation(MENTION_NAME, null))
            val accountInvalidations = AtomicInteger()
            val entityInvalidations = AtomicInteger()
            val observer = SnapshotStateObserver { it() }.apply { start() }
            try {
                observer.observeReads("account", { accountInvalidations.incrementAndGet() }) {
                    repeat(20) { assertColdAccountReadersReturnFallbacks(appState) }
                }
                observer.observeReads("entity", { entityInvalidations.incrementAndGet() }) {
                    repeat(20) { assertColdEntityReadersReturnFallbacks(appState) }
                }
                assertEquals("zero sync Main FFI calls on cold cache", 0, syncMainViolations.get())
                assertEquals("zero sync npub FFI calls on cold cache", 0, npubCalls.get())
                assertEquals("zero sync accountIdHex FFI calls on cold cache", 0, entityCalls.get())

                releaseWarms.countDown()
                runCurrent()
                assertTrue("off-main npub warm must execute", npubDone.await(5, TimeUnit.SECONDS))
                assertTrue("off-main accountIdHex warm must execute", entityDone.await(5, TimeUnit.SECONDS))
                // Both revisions are posted to Main after their cache writes.
                awaitMainSettled {
                    Snapshot.sendApplyNotifications()
                    accountInvalidations.get() >= 1 && entityInvalidations.get() >= 1
                }

                assertEquals("20 concurrent misses must coalesce into 1 npub FFI call", 1, npubCalls.get())
                assertEquals("20 concurrent misses must coalesce into 1 entity FFI call", 1, entityCalls.get())
                assertTrue("account revision must invalidate on npub warm", accountInvalidations.get() >= 1)
                assertTrue("entity revision must invalidate on bech32 warm", entityInvalidations.get() >= 1)

                assertWarmDisplayReadersHitCache(appState)
                assertEquals(1, npubCalls.get())
                assertEquals(1, entityCalls.get())
            } finally {
                releaseWarms.countDown()
                observer.stop()
            }
        }

    /** Verifies stale off-main warms completing after account reset are dropped deterministically. */
    @Test
    fun staleOffMainIdentityWarmsAreDroppedAfterAccountCacheReset() =
        runMainThreadTest {
            val started = CountDownLatch(2)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(2)
            val calls = AtomicInteger()
            val runtime =
                threadAssertingRuntime(
                    onNpub = {
                        calls.incrementAndGet()
                        started.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        PEER_NPUB.also { finished.countDown() }
                    },
                    onAccountIdHex = {
                        calls.incrementAndGet()
                        started.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        MENTION_HEX.also { finished.countDown() }
                    },
                )
            val appState = createAppState(runtime = runtime)
            try {
                assertEquals("", appState.npubForDisplay(PEER_HEX))
                assertNull(appState.accountIdHexForMention(MENTION_NPUB))
                runCurrent()
                assertTrue(started.await(5, TimeUnit.SECONDS))

                appState.clearCrossAccountCachesForTest()
                val npubRevAfterClear = appState.profileAccountRevisionForCompose(PEER_HEX)
                val entityRevAfterClear = appState.profiles.revisions.forEntity(MENTION_NPUB)
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                awaitMainSettled {
                    appState.profileScope.coroutineContext.job.children
                        .none { it.isActive }
                }

                assertNull("stale npub warm must not pollute cleared cache", appState.profiles.cachedNpub(PEER_HEX))
                assertEquals(
                    NostrEntityAccountIdLookup.Miss,
                    appState.profiles.nostrEntityAccountIds.lookup(MENTION_NPUB),
                )
                assertEquals(npubRevAfterClear, appState.profileAccountRevisionForCompose(PEER_HEX))
                assertEquals(entityRevAfterClear, appState.profiles.revisions.forEntity(MENTION_NPUB))
                assertEquals(2, calls.get())
            } finally {
                release.countDown()
            }
        }

    /** Verifies stale epoch reservations are rejected before touching the cleared registry (M4). */
    @Test
    fun staleEpochReservationCannotBlockFreshWarmAfterAccountCacheReset() =
        runMainThreadTest {
            val npubCalls = AtomicInteger()
            val runtime =
                threadAssertingRuntime(
                    onNpub = { hex ->
                        npubCalls.incrementAndGet()
                        PEER_NPUB.takeIf { hex == PEER_HEX } ?: error("unexpected npub($hex)")
                    },
                    onAccountIdHex = { null },
                )
            val appState = createAppState(runtime = runtime)
            val staleEpoch = appState.profileCacheLifetime.capture()
            appState.clearCrossAccountCachesForTest()

            assertNull(appState.profiles.readNpubPresentation(PEER_HEX, staleEpoch))
            assertEquals("stale epoch must not invoke FFI", 0, npubCalls.get())
            assertEquals(PEER_NPUB, appState.resolveNpubForDisplay(PEER_HEX))
            assertEquals(1, npubCalls.get())
        }

    /** Verifies 4-permit semaphore saturation across overlapping async and blocking warmers never deadlocks (B3). */
    @Test
    fun fourPermitSemaphoreSaturationDoesNotDeadlockConcurrentAsyncAndBlockingWarms() =
        runMainThreadTest {
            val hexes = (0 until 6).map { idx -> "%02x".format(idx + 0x10).repeat(32) }
            val npubs = hexes.mapIndexed { idx, _ -> "npub1" + ('a' + idx).toString().repeat(58) }
            val fourInFlight = CountDownLatch(4)
            val releaseGate = CountDownLatch(1)
            val runtime =
                threadAssertingRuntime(
                    onNpub = { hex ->
                        fourInFlight.countDown()
                        assertTrue(releaseGate.await(5, TimeUnit.SECONDS))
                        npubs[hexes.indexOf(hex)]
                    },
                    onAccountIdHex = { ref ->
                        fourInFlight.countDown()
                        assertTrue(releaseGate.await(5, TimeUnit.SECONDS))
                        hexes[npubs.indexOf(ref)]
                    },
                )
            val appState = createAppState(runtime = runtime)
            try {
                hexes.take(4).forEach { appState.npubForDisplay(it) }
                runCurrent()
                assertTrue("4 async owners must acquire all 4 permits", fourInFlight.await(5, TimeUnit.SECONDS))

                val blockingJob = async { appState.warmNpubsBlocking(hexes) }
                runCurrent()
                releaseGate.countDown()
                withContext(Dispatchers.Default) { withTimeout(5_000L) { blockingJob.await() } }
                hexes.forEachIndexed { idx, hex ->
                    assertEquals(npubs[idx], appState.profiles.cachedNpub(hex))
                }
            } finally {
                releaseGate.countDown()
            }
        }

    /** Verifies cancelling an owning consumer does not poison surviving joiners awaiting the same warm (M3). */
    @Test
    fun cancellingOwningConsumerDoesNotFailSurvivingJoiner() =
        runMainThreadTest {
            val started = CountDownLatch(2)
            val release = CountDownLatch(1)
            val runtime =
                threadAssertingRuntime(
                    onNpub = {
                        started.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        PEER_NPUB
                    },
                    onAccountIdHex = {
                        started.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        MENTION_HEX
                    },
                )
            val appState = createAppState(runtime = runtime)
            try {
                val npubOwner = async { appState.resolveNpubForDisplay(PEER_HEX) }
                val entityOwner = async { appState.resolveNostrEntityAccountIdHex(MENTION_NPUB) }
                runCurrent()
                assertTrue(started.await(5, TimeUnit.SECONDS))

                val npubJoiner = async { appState.resolveNpubForDisplay(PEER_HEX) }
                val entityJoiner = async { appState.resolveNostrEntityAccountIdHex(MENTION_NPUB) }
                runCurrent()

                npubOwner.cancelAndJoin()
                entityOwner.cancelAndJoin()
                release.countDown()

                assertEquals(
                    PEER_NPUB,
                    withContext(Dispatchers.Default) { withTimeout(5_000L) { npubJoiner.await() } },
                )
                assertEquals(
                    MENTION_HEX,
                    withContext(Dispatchers.Default) { withTimeout(5_000L) { entityJoiner.await() } },
                )
            } finally {
                release.countDown()
            }
        }

    /** Verifies reverse-seeding an npub also bumps entity observers waiting on that bech32 reference (M2). */
    @Test
    fun reverseSeedingNpubBumpsWaitingEntityObserverRevision() =
        runMainThreadTest {
            val runtime = threadAssertingRuntime(onNpub = { PEER_NPUB }, onAccountIdHex = { null })
            val appState = createAppState(runtime = runtime, productionReverseSeeding = true)
            val entityInvalidations = AtomicInteger()
            val observer = SnapshotStateObserver { it() }.apply { start() }
            try {
                observer.observeReads("entity", { entityInvalidations.incrementAndGet() }) {
                    assertNull(appState.profiles.nostrEntityAccountIdHex(PEER_NPUB))
                }
                appState.profiles.publishNpubPresentation(PEER_HEX, PEER_NPUB)
                Snapshot.sendApplyNotifications()
                assertTrue("reverse-seeding must bump entity revision", entityInvalidations.get() >= 1)
                assertEquals(PEER_HEX, appState.profiles.nostrEntityAccountIdHex(PEER_NPUB))
            } finally {
                observer.stop()
            }
        }

    /** Verifies roster snapshots (including roster-only members) and timeline preparation pre-warm off-main. */
    @Test
    fun memberSnapshotAndTimelinePreparationPreWarmIdentitiesOffMainBeforeUiRead() =
        runMainThreadTest {
            val npubCalls = AtomicInteger()
            val entityCalls = AtomicInteger()
            val runtime =
                threadAssertingRuntime(
                    onNpub = { hex ->
                        npubCalls.incrementAndGet()
                        when (hex) {
                            PEER_HEX -> PEER_NPUB
                            ROSTER_ONLY_HEX -> ROSTER_ONLY_NPUB
                            else -> VIEWER_NPUB
                        }
                    },
                    onAccountIdHex = { ref ->
                        entityCalls.incrementAndGet()
                        MENTION_HEX.takeIf { ref == MENTION_NPUB }
                    },
                )
            val appState = createAppState(runtime = runtime)
            val chatsController = ChatsController(appState)
            val controller = testConversationController(appState)
            try {
                chatsController.applyInitialMemberIdProjections(
                    listOf(AppGroupMemberIdsFfi(GROUP_HEX, listOf(VIEWER_HEX, ROSTER_ONLY_HEX), listOf(VIEWER_HEX))),
                    activeAccountIdHex = VIEWER_HEX,
                    requestProfileRefresh = false,
                )
                val page = TimelinePageFfi(listOf(mentionTimelineRecord()), false, false)
                controller.applyTimelinePage(page = page, replaceWindow = true, updatePagination = true)
                awaitMainSettled {
                    appState.profiles.cachedNpub(PEER_HEX) == PEER_NPUB &&
                        appState.profiles.cachedNpub(ROSTER_ONLY_HEX) == ROSTER_ONLY_NPUB &&
                        appState.profiles.nostrEntityAccountIds.lookup(MENTION_NPUB) ==
                        NostrEntityAccountIdLookup.Hit(MENTION_HEX)
                }

                val npubCountBeforeRead = npubCalls.get()
                val entityCountBeforeRead = entityCalls.get()
                assertEquals(PEER_NPUB, appState.npubForDisplay(PEER_HEX))
                assertEquals(ROSTER_ONLY_NPUB, appState.npubForDisplay(ROSTER_ONLY_HEX))
                assertEquals(MENTION_HEX, appState.accountIdHexForMention(MENTION_NPUB))
                assertEquals(npubCountBeforeRead, npubCalls.get())
                assertEquals(entityCountBeforeRead, entityCalls.get())
            } finally {
                controller.onCleared()
            }
        }

    /** Verifies structurally that AppProfileReaders and all Compose/UI sources never call sync FFI encoders (M1). */
    @Test
    fun profileDisplayReadersAndUiSourcesNeverInvokeRunBlockingOrSyncMarmotEncoding() {
        val readers = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppProfileReaders.kt")
        assertFalse("AppProfileReaders.kt must not use runBlocking", "runBlocking" in readers)
        listOf(
            "npubForDisplay",
            "shortNpub",
            "networkDisplayName",
            "mentionDisplayName",
            "lookupNostrEntityAccountIdForDisplay",
            "nostrEntityAccountIdHex",
            "accountIdHexForMention",
            "profileReferenceAccountIdHex",
            "isRosterMember",
        ).forEach { fn ->
            val declaration = extractFunctionDeclaration(readers, fn)
            assertFalse("$fn must not call marmot().npub synchronously", "marmot().npub(" in declaration)
            assertFalse(
                "$fn must not call marmot().accountIdHex synchronously",
                "marmot().accountIdHex(" in declaration,
            )
            assertFalse("$fn must not block via runBlocking", "runBlocking" in declaration)
        }
        val uiRoot = "/dev/ipf/whitenoise/android/ui/"
        val offenders =
            appMainKotlinFiles()
                .filter { it.invariantSeparatorsPath.contains(uiRoot) }
                .flatMap { file ->
                    file
                        .readLines()
                        .withIndex()
                        .filter { (_, line) ->
                            Regex("""\bappState\.npub\(""").containsMatchIn(line.substringBefore("//"))
                        }.map { (idx, _) -> "${file.name}:${idx + 1}" }
                }
        assertEquals("UI files must not call synchronous appState.npub()", emptyList<String>(), offenders)
    }

    /** Asserts every account-keyed UI display reader returns its immediate fallback on a cold cache. */
    private fun assertColdAccountReadersReturnFallbacks(appState: WhiteNoiseAppState) {
        assertEquals("", appState.npubForDisplay(PEER_HEX))
        assertEquals("", appState.shortNpub(PEER_HEX))
        assertEquals("", appState.networkDisplayName(PEER_HEX))
    }

    /** Asserts every bech32-keyed UI display reader returns its immediate fallback on a cold cache. */
    private fun assertColdEntityReadersReturnFallbacks(appState: WhiteNoiseAppState) {
        assertNull(appState.profiles.nostrEntityAccountIdHex(MENTION_NPUB))
        assertNull(appState.accountIdHexForMention(MENTION_NPUB))
        assertNull(appState.profileReferenceAccountIdHex(MENTION_NPUB))
        assertNull(appState.mentionDisplayName(MENTION_NPUB))
        assertFalse(appState.isRosterMember(MENTION_NPUB, listOf(member(MENTION_HEX))))
    }

    /** Asserts every UI display reader serves directly from cache after warming settles. */
    private fun assertWarmDisplayReadersHitCache(appState: WhiteNoiseAppState) {
        val expectedShort = IdentityFormatter.short(PEER_NPUB, prefix = 10, suffix = 8)
        assertEquals(PEER_NPUB, appState.npubForDisplay(PEER_HEX))
        assertEquals(expectedShort, appState.shortNpub(PEER_HEX))
        assertEquals(expectedShort, appState.networkDisplayName(PEER_HEX))
        assertEquals(MENTION_HEX, appState.accountIdHexForMention(MENTION_NPUB))
        assertEquals(MENTION_NAME, appState.mentionDisplayName(MENTION_NPUB))
        assertTrue(appState.isRosterMember(MENTION_NPUB, listOf(member(MENTION_HEX))))
    }

    /** Extracts either a block-bodied or expression-bodied declaration for [name] in [source]. */
    private fun extractFunctionDeclaration(
        source: String,
        name: String,
    ): String =
        runCatching { source.functionBody(name) }.getOrNull()
            ?: source
                .lineSequence()
                .firstOrNull { Regex("""fun\s+(?:[\w.<>]+\.)?$name\(""").containsMatchIn(it) }
            ?: error("Missing function declaration for $name")

    /** Builds a conversation controller fixture for roster and timeline pre-warm verification. */
    private fun testConversationController(appState: WhiteNoiseAppState): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup =
                StateRecords.groupRecord(
                    groupIdHex = GROUP_HEX,
                    nostrGroupIdHex = "55".repeat(32),
                    name = "Test Group",
                    admins = listOf(VIEWER_HEX),
                    selfMembership = SelfMembershipFfi.MEMBER,
                ),
            initialMemberSnapshot = GroupMemberSnapshot(listOf(member(VIEWER_HEX), member(PEER_HEX))),
            markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
        )

    private val createdAppStates = mutableListOf<WhiteNoiseAppState>()

    /** Builds a [WhiteNoiseAppState] wired to a thread-asserting native runtime proxy. */
    private fun createAppState(
        runtime: MarmotInterface,
        productionReverseSeeding: Boolean = false,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(InMemoryDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = VIEWER_HEX)),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { null },
                profileDisplayNameReader = { null },
                profileRefreshRequest = {},
                initialMarmotRuntime = AppMarmotRuntime("main-thread-npub-test", runtime),
            )
        if (productionReverseSeeding) {
            val field = AppProfilePresentations::class.java.getDeclaredField("accountIdHexResolver")
            field.isAccessible = true
            field.set(state.profiles, null)
        }
        return state.also { createdAppStates += it }
    }

    /** Creates a [MarmotInterface] proxy that records and throws if npub/accountIdHex runs on Main. */
    private fun threadAssertingRuntime(
        syncMainViolations: AtomicInteger = AtomicInteger(),
        onNpub: (String) -> String,
        onAccountIdHex: (String) -> String?,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "thread-asserting-marmot"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "npub" -> {
                    if (Thread.currentThread() === Looper.getMainLooper().thread) {
                        syncMainViolations.incrementAndGet()
                        throw AssertionError("marmot().npub() called synchronously on Main thread")
                    }
                    onNpub(args!![0] as String)
                }
                "accountIdHex" -> {
                    if (Thread.currentThread() === Looper.getMainLooper().thread) {
                        syncMainViolations.incrementAndGet()
                        throw AssertionError("marmot().accountIdHex() called synchronously on Main thread")
                    }
                    onAccountIdHex(args!![0] as String)
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface

    /** Runs a Main-thread test with deterministic Main scheduling and guaranteed scope teardown. */
    private fun runMainThreadTest(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                try {
                    withContext(NonCancellable) {
                        createdAppStates.forEach { state ->
                            state.profileScope.coroutineContext.job
                                .cancelAndJoin()
                        }
                        createdAppStates.clear()
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Pumps the Main test scheduler until [condition] holds or fails cleanly after 5 seconds. */
    private suspend fun TestScope.awaitMainSettled(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            runCurrent()
            ShadowLooper.idleMainLooper()
            if (condition()) return
            if (System.nanoTime() >= deadline) break
            Thread.sleep(5)
        }
        runCurrent()
        ShadowLooper.idleMainLooper()
        assertTrue("Condition did not settle within timeout", condition())
    }

    /** Constructs a minimal group member record for test rosters. */
    private fun member(hex: String) = AppGroupMemberRecordFfi(hex, null, false)

    /** Builds a received timeline record from [PEER_HEX] containing a mention of [MENTION_NPUB]. */
    private fun mentionTimelineRecord() =
        StateRecords
            .timelineRecord(
                messageIdHex = "aa".repeat(32),
                groupIdHex = GROUP_HEX,
                timelineAt = 1_000uL,
                receivedAt = 1_000uL,
                reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                sender = PEER_HEX,
                plaintext = "hello @$MENTION_NPUB",
            ).copy(contentTokens = mentionDocument(MENTION_NPUB))

    /** Builds a single-mention Markdown document referencing [bech32]. */
    private fun mentionDocument(bech32: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, bech32)),
                        ),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )

    private companion object {
        const val ACCOUNT_REF = "primary"
        val VIEWER_HEX = "11".repeat(32)
        val PEER_HEX = "22".repeat(32)
        val MENTION_HEX = "33".repeat(32)
        val GROUP_HEX = "44".repeat(32)
        val ROSTER_ONLY_HEX = "66".repeat(32)
        const val VIEWER_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqppppppppqqqqqqqqqqqqqqqqqqqqqqqkrvh2t"
        const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        const val MENTION_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val ROSTER_ONLY_NPUB = "npub1zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz5q8z9w"
        const val MENTION_NAME = "Mentioned Peer"
    }
}
