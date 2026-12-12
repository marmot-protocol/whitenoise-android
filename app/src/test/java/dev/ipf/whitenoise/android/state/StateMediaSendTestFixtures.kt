package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import dev.ipf.whitenoise.android.ui.conversation.nostr.noteBech32
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Rule
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Allocates a UniFFI handle without invoking its native-cleaner constructor. */
@Suppress("UNCHECKED_CAST")
internal inline fun <reified T> allocateMediaSendNativeStub(): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
}

internal fun mediaSendTransferStatus(
    phase: AttachmentTransferStateFfi = AttachmentTransferStateFfi.DOWNLOADING,
    attempt: ULong = 1u,
    received: ULong = 0u,
    total: ULong? = 100u,
    retryAt: ULong? = null,
    reference: String? = "reference",
) = AttachmentTransferStatusFfi(reference, phase, null, attempt, received, total, retryAt)

internal fun mediaSendZeroTransferStatus(s: AttachmentTransferStateFfi): AttachmentTransferStatusFfi {
    val none: ULong? = null
    return AttachmentTransferStatusFfi(null, s, null, 0u, 0u, none, none)
}

internal fun mediaSendTransferSnapshot(s: AttachmentTransferStateFfi): AttachmentTransferSnapshotFfi {
    val status = mediaSendZeroTransferStatus(s)
    return AttachmentTransferSnapshotFfi(listOf(status))
}

/** Bounded scripted [NativeTransferFeed]; [failOnEmpty] detects extra reads vs EOF-returning progress feeds. */
internal class QueuedMediaSendTransferFeed(
    statuses: List<AttachmentTransferStatusFfi>,
    private val failOnEmpty: Boolean = true,
) : NativeTransferFeed {
    private val remaining = ArrayDeque(statuses)
    var closes = 0

    override suspend fun next(): AttachmentTransferSnapshotFfi? =
        if (failOnEmpty) {
            AttachmentTransferSnapshotFfi(listOf(remaining.removeFirst()))
        } else {
            remaining.removeFirstOrNull()?.let { AttachmentTransferSnapshotFfi(listOf(it)) }
        }

    override fun close() {
        closes += 1
    }
}

internal fun queuedStateTransferFeed(vararg states: AttachmentTransferStateFfi) =
    QueuedMediaSendTransferFeed(states.map(::mediaSendZeroTransferStatus), failOnEmpty = true)

internal fun queuedStatusTransferFeed(items: List<AttachmentTransferStatusFfi>): QueuedMediaSendTransferFeed {
    val copy = items.toList()
    return QueuedMediaSendTransferFeed(copy, failOnEmpty = false)
}

/** Channel-backed [NativeTransferFeed] delivering exact snapshots or typed errors on demand. */
internal class ScriptedMediaSendTransferFeed(
    initialState: AttachmentTransferStateFfi? = null,
) : NativeTransferFeed {
    private val deliveries = Channel<Result<AttachmentTransferSnapshotFfi?>>(Channel.UNLIMITED)
    val closed = AtomicBoolean()
    val reads = AtomicInteger()

    init {
        initialState?.let(::deliver)
    }

    override suspend fun next(): AttachmentTransferSnapshotFfi? {
        reads.incrementAndGet()
        return deliveries.receive().getOrThrow()
    }

    override fun close() {
        closed.set(true)
        deliveries.trySend(Result.success(null))
    }

    fun deliver(state: AttachmentTransferStateFfi) {
        deliveries.trySend(Result.success(mediaSendTransferSnapshot(state)))
    }

    fun fail(error: Throwable) {
        deliveries.trySend(Result.failure(error))
    }
}

internal suspend fun withMediaSendLeaseRoot(block: suspend (File) -> Unit) {
    val root = File(System.getProperty("java.io.tmpdir"), "native-attachment-${System.nanoTime()}").apply { mkdirs() }
    try {
        block(root)
    } finally {
        root.deleteRecursively()
    }
}

/** Shared Compose rule, main scope, looper budget, and latch cleanup for event-card later-page tests (#2238). */
internal abstract class EventCardLaterPageTestBase {
    @get:Rule
    val composeRule = createComposeRule()

    protected val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    open fun tearDownEventCardScope() = testScope.cancel()

    protected fun advanceMainLooperPast(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms + 1L))

    protected fun EventCardConversationFixture.drainLiveWindows(): Boolean {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(8L))
        return controller.timeline.isNotEmpty()
    }

    protected fun EventCardConversationFixture.useWithLatches(
        vararg latches: CountDownLatch,
        block: EventCardConversationFixture.() -> Unit,
    ) {
        try {
            block()
        } finally {
            latches.forEach { it.countDown() }
            close()
        }
    }

    protected fun withLatchedEventCardFixture(
        snapshotPage: TimelinePageFfi,
        backwardsPage: TimelinePageFfi = timelinePage(),
        anchorPage: TimelinePageFfi? = null,
        seedOptimistic: (WhiteNoiseAppState) -> Unit = {},
        block: EventCardConversationFixture.(CountDownLatch) -> Unit,
    ) {
        val read = CountDownLatch(1)
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = snapshotPage,
            backwardsPage = backwardsPage,
            anchorPage = anchorPage,
            seedOptimistic = seedOptimistic,
            cacheRead = latchedCacheRead(read),
        ).useWithLatches(read) { block(read) }
    }

    protected fun eventCardIdOf(index: Int): String = index.toString(16).padStart(64, '0')

    protected fun eventCardRows(times: IntRange): List<TimelineMessageRecordFfi> =
        times.map { i ->
            timelineRecord(i.toString(16).padStart(64, 'c'), i.toULong(), "nostr:${noteBech32(eventCardIdOf(i))}")
        }

    protected fun EventCardConversationFixture.composedCardStates() = composed.map(::describe)

    protected fun EventCardConversationFixture.distinctComposedCardStates() = composedCardStates().distinct()

    protected fun EventCardConversationFixture.loadedComposedCardSet(): Set<String> {
        val states = composedCardStates()
        return states.filter { it.startsWith(LOADED) }.toSet()
    }

    protected fun latchedCacheRead(
        latch: CountDownLatch,
        seconds: Long = EventCardConversationFixture.READ_BLOCK_SECONDS,
    ): () -> Unit = { latch.await(seconds, TimeUnit.SECONDS) }

    protected fun EventCardConversationFixture.openAndAwaitReady() {
        compose()
        awaitIdleCondition { controller.hasPreparedInitialPresentation }
    }
}

internal val ConversationController.soleTimelineStatus: MessageStatus
    get() = timeline.single().status

internal suspend fun ConversationController.cancelPendingMessage(record: AppMessageRecordFfi = soleTimelineRecord) =
    deleteMessage(record, presentFailure = false)

internal fun relayRejectedFailure() = MarmotKitException.Publish("relay rejected event")

internal fun connectRelayFailure() = MarmotKitException.Publish("connect relay failed")

internal fun sendTimedOutFailure() = MarmotKitException.Publish("send event timed out")
