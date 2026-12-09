package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaWorkerReadiness
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.startCoroutine

/**
 * #2149: a cold start's first chat-list frame draws the peer's stored avatar, not generated initials. The
 * restored snapshot decodes MDK's stored bytes for the first visible rows before it publishes, so the
 * controller's first-frame seed finds pixels; a slow read gives up within the budget instead of holding
 * the frame.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class FirstFrameDurableAvatarsTest {
    private val controllers = mutableListOf<ChatsController>()
    private val storedReadReleases = mutableListOf<CompletableDeferred<Unit>>()

    /** Starts every test with an empty decoded-pixel cache. */
    @Before
    fun clearPixels() {
        AvatarImageLoader.clear()
    }

    /** Releases controllers and decoded pixels. */
    @After
    fun tearDown() {
        storedReadReleases.forEach { it.complete(Unit) }
        controllers.forEach(ChatsController::onCleared)
        AvatarImageLoader.clear()
    }

    /** Only renderable assets of visible rows are decoded, pinned first, then by most recent activity. */
    @Test
    fun firstFrameAssetsFollowVisibleOrderAndSkipArchivedOrUnrenderableRows() {
        val rows =
            listOf(
                presented(row("old", activity = 1uL), asset("old")),
                presented(row("archived", activity = 9uL).copy(archived = true), asset("archived")),
                presented(row("missing", activity = 8uL), asset("missing", AvatarAvailabilityFfi.MISSING)),
                presented(row("recent", activity = 5uL), asset("recent")),
                presented(row("pinned", activity = 0uL).copy(pinned = true), asset("pinned")),
                presented(row("none", activity = 7uL), null),
            )

        assertEquals(
            listOf("pinned", "recent", "old"),
            firstFrameDurableAvatarAssets(rows).map(AvatarAssetFfi::target),
        )
    }

    /**
     * The chat at manual pin position 0 sorts first even though 25 other pinned chats have newer activity, so
     * it must be decoded. A pending invitation follows the whole pinned block, here past the 24-row window.
     */
    @Test
    fun firstManualPinIsDecodedAndAnInviteFollowsThePinnedBlock() {
        val pinnedByActivity =
            (1..FIRST_FRAME_DURABLE_AVATAR_ROWS + 1).map { position ->
                pinnedRow("pinned-$position", position.toUInt(), activity = 1_000uL + position.toULong())
            }
        val firstPin = pinnedRow(FIRST_PIN, 0u, activity = 1uL)
        val pending = row(PENDING, activity = 2uL).copy(pendingConfirmation = true)
        val rows = (pinnedByActivity + firstPin + pending).map { presented(it, asset(it.groupIdHex)) }

        val selected = firstFrameDurableAvatarAssets(rows).map(AvatarAssetFfi::target)

        assertEquals(FIRST_FRAME_DURABLE_AVATAR_ROWS, selected.size)
        assertEquals(listOf(FIRST_PIN, "pinned-1"), selected.take(2))
        assertTrue("the invite sorts after every pin", PENDING !in selected)
    }

    /** Past the 24-row window, a chat raised by a newer draft sorts first and must be decoded. */
    @Test
    fun draftRaisedChatIsDecodedPastTheWindow() {
        val newer =
            (1..FIRST_FRAME_DURABLE_AVATAR_ROWS + 6).map { index ->
                row("recent-$index", activity = 1_000uL + index.toULong())
            }
        val drafted = row(DRAFTED, activity = 1uL)
        val rows = (newer + drafted).map { presented(it, asset(it.groupIdHex)) }

        val withoutDraft = firstFrameDurableAvatarAssets(rows).map(AvatarAssetFfi::target)
        val withDraft =
            firstFrameDurableAvatarAssets(rows) { id -> 10_000uL.takeIf { id == DRAFTED } }.map(AvatarAssetFfi::target)

        assertTrue("an old chat without a draft stays outside the window", DRAFTED !in withoutDraft)
        assertEquals(DRAFTED, withDraft.first())
        assertEquals(FIRST_FRAME_DURABLE_AVATAR_ROWS, withDraft.size)
    }

    /** The window is bounded to the rows the first frame seeds. */
    @Test
    fun firstFrameAssetsAreBoundedToTheSeededRows() {
        val rows =
            (0 until FIRST_FRAME_DURABLE_AVATAR_ROWS + 5).map { presented(row("g$it", it.toULong()), asset("g$it")) }

        assertEquals(FIRST_FRAME_DURABLE_AVATAR_ROWS, firstFrameDurableAvatarAssets(rows).size)
    }

    /** Pre-existing stored bytes are decoded before publication, so the first frame seeds the avatar. */
    @Test
    fun restoredDirectRowSeedsTheStoredAvatarOnItsFirstFrame() {
        val storedBytes = payload()
        val fixture = NativeAvatars { listOf(storedBytes) }
        val stored = presented(row(GROUP), asset(GROUP), peerPresentation())

        withAvatarClock { scheduler ->
            val handoff = fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(stored))
            assertEquals(0L, scheduler.currentTime)
            assertEquals(listOf(asset(GROUP).cacheKey(ACCOUNT)), handoff.map(FirstFrameDurableAvatar::key))
        }

        assertEquals(1, fixture.reads.get())
        assertEquals("a restored frame never starts acquisition", 0, fixture.requests.get())
        assertNotNull(AvatarImageLoader.cachedImage(checkNotNull(asset(GROUP).cacheKey(ACCOUNT))))
        val item = firstFrame(fixture.state, stored).items.single()
        assertEquals(asset(GROUP), item.selectedAvatarAsset)
        assertEquals(ChatListAvatarSource.DURABLE, item.firstFrameAvatar?.source)
        assertNull(item.memberSnapshot)
    }

    /**
     * #3535: a restored direct row whose peer has a private picture prepares that picture with the public one, from
     * the local file only, so the row's first frame can draw it instead of the public picture it replaces.
     */
    @Test
    fun restoredDirectRowPreparesThePeersPrivatePicture() {
        val fixture = NativeAvatars { listOf(payload()) }
        val store = fixture.state.contactPictureStore
        store.save(ACCOUNT, PEER, "", "", ContactPictureChange.Replace(contactPicturePng(Color.RED))) { true }
        val picture = checkNotNull(store.reference(ACCOUNT, PEER))
        AvatarImageLoader.clear()
        val restored = presented(row(GROUP), asset(GROUP))

        withAvatarClock {
            val handoff = fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(restored))
            assertEquals(setOf(asset(GROUP).cacheKey(ACCOUNT), picture.cacheKey), handoff.map { it.key }.toSet())
        }

        val image = checkNotNull(AvatarImageLoader.cachedImage(picture.cacheKey))
        assertEquals(Color.RED, image.asAndroidBitmap().getPixel(0, 0))
        assertEquals("a restored frame never starts acquisition", 0, fixture.requests.get())
    }

    @Test
    fun restoredRowsShareOneNativeReadAndKeepOnlyMatchingRevisions() {
        val otherGroup = "d2".repeat(16)
        val staleGroup = "d3".repeat(16)
        val fixture =
            NativeAvatars {
                listOf(
                    payload(),
                    payload().copy(reference = "stored-$otherGroup"),
                    payload().copy(reference = "stored-$staleGroup", contentRevision = 2uL),
                )
            }
        val rows = listOf(GROUP, otherGroup, staleGroup).map { presented(row(it), asset(it)) }

        withAvatarClock {
            val handoff = fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, rows)
            assertEquals(
                setOf(asset(GROUP).cacheKey(ACCOUNT), asset(otherGroup).cacheKey(ACCOUNT)),
                handoff.map { it.key }.toSet(),
            )
        }

        assertEquals(1, fixture.reads.get())
        assertEquals(0, fixture.requests.get())
    }

    /** A read that never answers cannot hold the restored frame past the budget. */
    @Test
    fun slowStoredReadGivesUpWithinTheBudget() {
        val readEntered = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>().also(storedReadReleases::add)
        val fixture =
            NativeAvatars {
                readEntered.complete(Unit)
                releaseRead.await()
                emptyList()
            }
        val stored = presented(row(GROUP), asset(GROUP), peerPresentation())

        withAvatarClock { scheduler ->
            val prewarm =
                async(UnconfinedTestDispatcher(scheduler)) {
                    fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(stored))
                }
            readEntered.await()
            scheduler.advanceTimeBy(FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS - 1)
            scheduler.runCurrent()
            assertTrue("prewarm still waits at 249ms", !prewarm.isCompleted)
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()
            // The detached stored read remains pending; only its frame waiter times out.
            val handoff = prewarm.await()
            assertTrue(handoff.isEmpty())
            assertEquals(FIRST_FRAME_DURABLE_AVATAR_BUDGET_MS, scheduler.currentTime)
        }
        assertEquals(1, fixture.reads.get())
        assertEquals("a timed-out frame never starts acquisition", 0, fixture.requests.get())
        assertNull(AvatarImageLoader.cachedImage(checkNotNull(asset(GROUP).cacheKey(ACCOUNT))))
        assertNull(firstFrame(fixture.state, stored).items.single().firstFrameAvatar)
    }

    /**
     * A prewarm decode still queued when the budget ends, with no row mounted to ask for it again, is skipped
     * instead of reading bytes and starting a worker after the user has moved on (#3819).
     */
    @Test
    fun aPrewarmDecodeStillQueuedAfterTheBudgetIsSkipped() =
        runBlocking<Unit> {
            val fixture = NativeAvatars { listOf(payload()) }
            val stored = presented(row(GROUP), asset(GROUP), peerPresentation())
            val key = checkNotNull(asset(GROUP).cacheKey(ACCOUNT))
            val release = CompletableDeferred<Unit>()
            val blockers = fillStoredLane(release)

            fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(stored))
            assertTrue("the prewarm decode is still queued after the budget", AvatarImageLoader.isInFlightForTest(key))
            release.complete(Unit)
            blockers.awaitAll()
            withTimeout(SETTLE_TIMEOUT_MS) { while (AvatarImageLoader.isInFlightForTest(key)) delay(1) }

            assertEquals("a skipped decode reads no bytes", 0, fixture.reads.get())
            assertNull(AvatarImageLoader.cachedImage(key))
        }

    /** Holds both stored-decode slots until [release], so a later stored decode queues behind them. */
    private suspend fun CoroutineScope.fillStoredLane(release: CompletableDeferred<Unit>): List<Deferred<Any?>> {
        val started = AtomicInteger()
        val bothBlocking = CompletableDeferred<Unit>()
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        val blockers =
            (1..2).map { index ->
                async(Dispatchers.IO) {
                    AvatarImageLoader.loadStored(
                        "marmot-avatar:owner:blocker-$index@1",
                        lifetime,
                        MediaTrustDomain.PublicProfiles("owner"),
                    ) {
                        if (started.incrementAndGet() == 2) bothBlocking.complete(Unit)
                        release.await()
                        null
                    }
                }
            }
        withTimeout(SETTLE_TIMEOUT_MS) { bothBlocking.await() }
        return blockers
    }

    /** A quick switch neither reads nor waits for an avatar whose decode needs a new worker (#3496). */
    @Test
    fun quickSwitchSkipsAnAvatarThatNeedsANewWorker() =
        withDecoderWorkers(ready = false) {
            val fixture = NativeAvatars { awaitCancellation() }
            val stored = presented(row(GROUP), asset(GROUP), peerPresentation())

            val handoff =
                withAvatarClock { scheduler ->
                    val result =
                        fixture.state.prewarmFirstFrameDurableAvatars(
                            ACCOUNT,
                            listOf(stored),
                            FirstFrameAvatarPreparation(awaitColdWorkers = false),
                        )
                    assertEquals(0L, scheduler.currentTime)
                    result
                }

            assertEquals("no stored bytes are read for a cold worker", 0, fixture.reads.get())
            assertTrue(handoff.isEmpty())
        }

    /** A quick switch still decodes an avatar whose domain a running worker serves. */
    @Test
    fun quickSwitchDecodesAnAvatarARunningWorkerServes() =
        withDecoderWorkers(ready = true) {
            val storedBytes = payload()
            val fixture = NativeAvatars { listOf(storedBytes) }
            val stored = presented(row(GROUP), asset(GROUP), peerPresentation())

            val handoff =
                withAvatarClock { scheduler ->
                    val result =
                        fixture.state.prewarmFirstFrameDurableAvatars(
                            ACCOUNT,
                            listOf(stored),
                            FirstFrameAvatarPreparation(awaitColdWorkers = false),
                        )
                    assertEquals(0L, scheduler.currentTime)
                    result
                }

            assertEquals(1, fixture.reads.get())
            assertEquals("a quick switch never starts acquisition", 0, fixture.requests.get())
            assertNotNull(AvatarImageLoader.cachedImage(checkNotNull(asset(GROUP).cacheKey(ACCOUNT))))
            assertEquals(listOf(asset(GROUP).cacheKey(ACCOUNT)), handoff.map(FirstFrameDurableAvatar::key))
        }

    /** Pixels already decoded are handed off on a quick switch even when no worker is running. */
    @Test
    fun quickSwitchHandsOffPixelsAlreadyDecoded() {
        val storedBytes = payload()
        val fixture = NativeAvatars { listOf(storedBytes) }
        val stored = presented(row(GROUP), asset(GROUP), peerPresentation())
        withAvatarClock { scheduler ->
            val handoff = fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(stored))
            assertEquals(0L, scheduler.currentTime)
            assertEquals(listOf(asset(GROUP).cacheKey(ACCOUNT)), handoff.map(FirstFrameDurableAvatar::key))
        }

        withDecoderWorkers(ready = false) {
            val handoff =
                withAvatarClock { scheduler ->
                    val result =
                        fixture.state.prewarmFirstFrameDurableAvatars(
                            ACCOUNT,
                            listOf(stored),
                            FirstFrameAvatarPreparation(awaitColdWorkers = false),
                        )
                    assertEquals(0L, scheduler.currentTime)
                    result
                }

            assertEquals("the cached pixels need no second read", 1, fixture.reads.get())
            assertEquals(listOf(asset(GROUP).cacheKey(ACCOUNT)), handoff.map(FirstFrameDurableAvatar::key))
        }
    }

    @Test
    fun aCacheClearRetiresPixelsThatAreStillInAnAccountHandoff() {
        val storedBytes = payload()
        val fixture = NativeAvatars { listOf(storedBytes) }
        val stored = presented(row(GROUP), asset(GROUP), peerPresentation())
        val avatars = withAvatarClock { fixture.state.prewarmFirstFrameDurableAvatars(ACCOUNT, listOf(stored)) }
        val key = avatars.single().key
        assertNotNull(AvatarImageLoader.cachedImage(key))

        fixture.state.displayAvatars.retirePending(ACCOUNT)
        AvatarImageLoader.clearStoredAvatars()
        AccountSwitchLocalSnapshot(
            accountRef = ACCOUNT,
            activeAccountIdHex = null,
            rows = listOf(stored.row),
            groups = emptyList(),
            memberIds = emptyList(),
            profiles = emptyList(),
            firstFrameAvatars = avatars,
        ).installFirstFrameDurableAvatars()

        assertNull(AvatarImageLoader.cachedImage(key))
    }

    /** Keeps the caller's budget clock still while real IO/native decoding runs; only tests advance it. */
    private fun <T> withAvatarClock(block: suspend CoroutineScope.(TestCoroutineScheduler) -> T): T =
        runBlocking {
            // A real-clock hang guard, independent of the caller's manually advanced avatar budget.
            withTimeout(30_000L) {
                val scheduler = TestCoroutineScheduler()
                withContext(UnconfinedTestDispatcher(scheduler)) { block(scheduler) }
            }
        }

    /** Runs [block] with a codec fixture whose workers are all running when [ready], or none when not. */
    private fun withDecoderWorkers(
        ready: Boolean,
        block: () -> Unit,
    ) {
        IsolatedMediaDecoder.installTestTransport(if (ready) TestMediaDecodeTransport else ColdWorkers)
        try {
            block()
        } finally {
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        }
    }

    /** The JVM codec fixture, reporting that no domain has a running worker. */
    private object ColdWorkers :
        MediaDecodeTransport by TestMediaDecodeTransport,
        MediaWorkerReadiness {
        /** No decode can start without a new worker. */
        override fun servableNow(domains: List<MediaTrustDomain>): Set<MediaTrustDomain> = emptySet()
    }

    /** Builds a controller whose first frame is the restored MDK snapshot. */
    private fun firstFrame(
        state: WhiteNoiseAppState,
        vararg rows: PresentedChatRowFfi,
    ): ChatsController =
        ChatsController(
            appState = state,
            initialAccountRef = ACCOUNT,
            memberSnapshotLoader = { _, _ -> awaitCancellation() },
            initialLocalSnapshot =
                AccountSwitchLocalSnapshot(
                    accountRef = ACCOUNT,
                    activeAccountIdHex = ACCOUNT_HEX,
                    rows = rows.map(PresentedChatRowFfi::row),
                    groups = emptyList(),
                    memberIds = emptyList(),
                    profiles = emptyList(),
                    presentedRows = rows.toList(),
                ),
        ).also(controllers::add)

    /** Counts native avatar calls; bytes come only from MDK's local store. */
    private class NativeAvatars(
        read: suspend () -> List<AvatarBytesFfi>,
    ) {
        val reads = AtomicInteger()
        val requests = AtomicInteger()
        private val native =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                proxy,
                method,
                arguments,
                ->
                when (method.name.substringBefore('-')) {
                    "readAvatarAssets" -> {
                        reads.incrementAndGet()
                        val operation: suspend () -> List<AvatarBytesFfi> = { read() }
                        @Suppress("UNCHECKED_CAST")
                        operation.startCoroutine(arguments!!.last() as Continuation<List<AvatarBytesFfi>>)
                        COROUTINE_SUSPENDED
                    }
                    "requestAvatarAssets" -> requests.incrementAndGet().let { emptyList<AvatarAssetFfi>() }
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    "toString" -> "NativeAvatars"
                    else -> error("Unexpected native operation: ${method.name}")
                }
            } as MarmotInterface
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(NoDrafts),
                accountIdHexResolver = { ACCOUNT_HEX },
                accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_HEX, true, false, false, true, false)),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("first-frame-avatar-test", native),
            )
    }

    /** Drafts are irrelevant to row presentation. */
    private object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT = "owner"
        val ACCOUNT_HEX = "00".repeat(32)
        val GROUP = "d1".repeat(16)
        val PEER = "aa".repeat(32)
        const val NANOS_PER_MS = 1_000_000L
        const val SETTLE_TIMEOUT_MS = 5_000L
        const val FIRST_PIN = "first-pin"
        const val PENDING = "pending-invitation"
        const val DRAFTED = "drafted"

        /** An unnamed direct row as MDK stores it. */
        fun row(
            group: String,
            activity: ULong = 2uL,
        ): ChatListRowFfi =
            notificationChatListRow().copy(
                groupIdHex = group,
                title = "",
                groupName = "",
                conversationKind = ChatConversationKindFfi.DIRECT,
                activitySortAt = activity,
                lastMessage = null,
            )

        /** A pinned unnamed direct row at engine-normalized manual [position]. */
        fun pinnedRow(
            group: String,
            position: UInt,
            activity: ULong,
        ): ChatListRowFfi = row(group, activity).copy(pinned = true, pinnedPosition = position)

        /** MDK's stored avatar selection for [target]. */
        fun asset(
            target: String,
            availability: AvatarAvailabilityFfi = AvatarAvailabilityFfi.READY,
        ) = AvatarAssetFfi(target, "stored-$target", availability, AvatarAcquisitionStateFfi.IDLE, 1uL, 1_024uL)

        /** The stored bytes MDK returns for the [GROUP] asset. */
        fun payload() =
            AvatarBytesFfi(
                "stored-$GROUP",
                AvatarAvailabilityFfi.READY,
                1uL,
                1_024uL,
                false,
                png(),
                "image/png",
                64u,
                64u,
            )

        /** MDK's cached direct-peer presentation with a peer-sourced picture. */
        fun peerPresentation() =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal("Durable Peer"),
                avatar = SelectedAvatarFfi.RemoteImage("https://example.invalid/peer.png", "peer-picture"),
                titleSource = PresentationSourceFfi.PEER_PROFILE,
                avatarSource = PresentationSourceFfi.PEER_PROFILE,
                peerId = PEER,
                resolution = PresentationResolutionFfi.CACHED,
            )

        /** Pairs a row with its presentation and stored avatar. */
        fun presented(
            row: ChatListRowFfi,
            asset: AvatarAssetFfi?,
            presentation: ConversationPresentationFfi = peerPresentation(),
        ) = PresentedChatRowFfi(null, emptyChatRowPreview(), noChatRowActions(), row, presentation, asset)

        /** A small opaque PNG. */
        fun png(): ByteArray {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(0x1E, 0x88, 0xE5))
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }
}
