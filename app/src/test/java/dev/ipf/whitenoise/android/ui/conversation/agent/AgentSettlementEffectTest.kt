package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.MessageUpdateFfi
import dev.ipf.marmotkit.MessagesSubscription
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.state.nativeBoundary
import dev.ipf.whitenoise.android.state.prepareMountedAgentModelPrompt
import dev.ipf.whitenoise.android.state.scriptedMediaSendAppState
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRequestProgressTest.ModelChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the history reader and the subscription together across the two gaps in live receipt delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSettlementEffectTest {
    @get:Rule
    val rule = createComposeRule()

    /** A reply followed by 31 other events belongs to the opening snapshot, even if Send wins the race. */
    @Test
    fun mountedSendKeepsDraftWhileSnapshotCatchesUp() {
        val native = Receipts()
        observe(native) { controller ->
            val progress = native.chat.progress
            runBlocking {
                assertNull(controller.appState.prepareMountedAgentModelPrompt(controller, progress, "prompt", false))
            }
            assertEquals(listOf(32u), native.reads)
        }
        assertEquals(listOf(32u), native.subscriptions)
        assertEquals(listOf(32u), native.reads)
    }

    /** The first stream ends before a reply. The second snapshot owns a reply missed by recovery. */
    @Test
    fun reconnectsForReceiptAfterRecoveryRead() {
        val native = Receipts(disconnect = true)
        observe(native)
        assertEquals(listOf(32u, 32u), native.subscriptions)
    }

    /** A Stop receipt can arrive during reconnect even when there is no model change. */
    @Test
    fun reconnectsWhenOnlyStopIsPending() {
        val turn = AgentRecordingFixtures.load("codex_approval_allowed", events = 3).last().record
        val progress = AgentRequestProgress()
        progress.begin(turn.messageIdHex, turn.sender)
        progress.completeAdmission(turn.messageIdHex, AgentRequestAdmission("stop"))
        val receipt = turn.copy(kind = 9uL, tags = listOf(MessageTagFfi(listOf("settles", "stop"))))
        val subscriptions = CopyOnWriteArrayList<UInt>()
        val engine =
            nativeBoundary { name, args ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> emptyList<AppMessageRecordFfi>()
                    "subscribeMessages" -> {
                        subscriptions.add(args[2] as UInt)
                        val eof = subscriptions.size == 1
                        ScriptedStream.create(eof) { if (eof) emptyList() else listOf(receipt) }
                    }
                    else -> error("Unexpected call $name")
                }
            }
        val app = scriptedMediaSendAppState(Dispatchers.IO, engine)
        val controller = fileBackedController(app) { _, _ -> error("unused") }
        try {
            rule.setContent { ObserveAgentSettlementEvents(controller, progress) }
            rule.waitUntil(10_000) { progress.status(turn.messageIdHex) == AgentRequestStatus.Idle }
            assertEquals(listOf(32u, 32u), subscriptions)
        } finally {
            controller.onCleared()
        }
    }

    /**
     * A Stop sent before the stream opens reads only the newest page. After the stream ends, a Stop request inside the
     * reconnect snapshot can have a refusal only in older history.
     */
    @Test
    fun reconnectRecoversOlderStopRefusalWhileRequestIsVisible() {
        val native = StopRefusalReceipts()
        val progress = AgentRequestProgress()
        progress.begin(native.turn.messageIdHex, native.turn.sender)
        progress.completeAdmission(native.turn.messageIdHex, AgentRequestAdmission(native.request.messageIdHex))
        val app = scriptedMediaSendAppState(Dispatchers.IO, native.engine())
        val controller = fileBackedController(app) { _, _ -> error("unused") }
        try {
            rule.setContent {
                ObserveAgentSettlements(controller, progress, emptyList())
                ObserveAgentSettlementEvents(controller, progress)
            }
            rule.waitUntil(10_000) { progress.status(native.turn.messageIdHex) == AgentRequestStatus.Idle }
            assertEquals(listOf(32u, 32u, 400u), native.reads.take(3))
            assertTrue(progress.admittedEventIds.isEmpty())
        } finally {
            controller.onCleared()
        }
    }

    /** A burst before registration displaces both the request and its reply from the full snapshot. */
    @Test
    fun fullSnapshotMissingTheRequestRecoversBuriedReceipt() {
        val native = Receipts(buried = true)
        observe(native)
        assertEquals(listOf(32u, 32u, 400u), native.reads)
        assertEquals(listOf(32u), native.subscriptions)
    }

    /** A burst during backoff can bury the reply after the first recovery already returned empty. */
    @Test
    fun reconnectRecoversReceiptBuriedDuringBackoff() {
        val native = Receipts(disconnect = true, buried = true)
        observe(native)
        assertEquals(2, native.reads.count { it == 400u })
        assertEquals(listOf(32u, 32u), native.subscriptions)
    }

    /** Further full snapshots must let a slow history read deliver the receipt it already found. */
    @Test
    fun repeatedReconnectsKeepAnInFlightRecovery() {
        val native = Receipts(buried = true, holdRecovery = true)
        observe(native)
        assertEquals(1, native.reads.count { it == 400u })
    }

    /** Hold the snapshot until both independent effects have started. */
    private fun observe(
        native: Receipts,
        onOpening: (ConversationController) -> Unit = {},
    ) {
        val chat = native.chat
        val app = scriptedMediaSendAppState(Dispatchers.IO, native.engine())
        val controller = fileBackedController(app) { _, _ -> error("unused") }
        try {
            rule.setContent {
                ObserveAgentSettlements(controller, chat.progress, emptyList())
                ObserveAgentSettlementEvents(controller, chat.progress)
            }
            val page = if (native.disconnect) 400u else 32u
            rule.waitUntil(10_000) { page in native.reads && native.opening.count == 0L }
            rule.runOnIdle {
                assertEquals(AgentModelChangeStatus.Pending, chat.progress.modelChange(chat.agent)?.status)
                onOpening(controller)
            }
            native.release.countDown()
            if (native.holdRecovery) {
                rule.waitUntil(10_000) { 400u in native.reads }
                rule.runOnIdle {
                    repeat(3) {
                        chat.progress.recoverUnsettledSnapshotRequests(setOf(chat.request.messageIdHex), emptySet())
                    }
                }
                rule.waitForIdle()
                native.resumeRecovery.countDown()
            }
            rule.waitUntil(10_000) { chat.progress.modelChange(chat.agent)?.status == AgentModelChangeStatus.Confirmed }
        } finally {
            native.resumeRecovery.countDown()
            native.release.countDown()
            controller.onCleared()
        }
    }

    private class Receipts(
        val disconnect: Boolean = false,
        val buried: Boolean = false,
        val holdRecovery: Boolean = false,
    ) {
        val chat = ModelChat()
        val reads = CopyOnWriteArrayList<UInt>()
        val subscriptions = CopyOnWriteArrayList<UInt>()
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resumeRecovery = CountDownLatch(1)

        /** Script the two native reads independently so the history can finish before the snapshot. */
        fun engine(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (val name = method.name.substringBefore('-')) {
                    "toString" -> "settlement-stream"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> history(args!![2] as UInt?)
                    "subscribeMessages" -> subscribe(args!![2] as UInt, args[3] as List<*>)
                    else -> error("Unexpected call $name")
                }
            } as MarmotInterface

        private fun history(limit: UInt?): List<AppMessageRecordFfi> {
            if (limit == null) return listOf(chat.request)
            val older = if (buried && release.count == 0L && limit > 32u) listOf(chat.receipt) else emptyList()
            reads.add(limit)
            if (holdRecovery && limit > 32u) assertTrue(resumeRecovery.await(15, TimeUnit.SECONDS))
            return older + List(32) { chat.row.record }
        }

        private fun subscribe(
            limit: UInt,
            kinds: List<*>,
        ): MessagesSubscription {
            check(chat.request.kind in kinds)
            subscriptions.add(limit)
            val eof = disconnect && subscriptions.size == 1
            return ScriptedStream.create(eof) {
                if (eof) return@create emptyList()
                opening.countDown()
                assertTrue(release.await(15, TimeUnit.SECONDS))
                if (buried) return@create List(32) { chat.row.record }
                (listOf(chat.receipt) + List(31) { chat.row.record }).takeLast(limit.toInt())
            }
        }
    }
}

/** Let the opening history read finish before reconnect makes an older Stop refusal visible. */
private class StopRefusalReceipts {
    val turn = AgentRecordingFixtures.load("codex_approval_allowed", events = 3).last().record
    val request =
        turn.copy(
            messageIdHex = "stop",
            direction = "sent",
            kind = AgentItemReader.REQUEST_KIND,
            tags = listOf(MessageTagFfi(listOf("p", turn.sender))),
            recordedAt = turn.recordedAt + 1uL,
        )
    private val refusal =
        turn.copy(
            messageIdHex = "refusal",
            kind = 9uL,
            plaintext = "Nothing to stop",
            tags = listOf(MessageTagFfi(listOf("settles", request.messageIdHex))),
        )
    private val firstHistory = CountDownLatch(1)
    private val refusalAvailable = AtomicBoolean(false)
    private val firstSubscription = AtomicBoolean(true)
    val reads = CopyOnWriteArrayList<UInt>()

    /** Script native history and snapshot reads independently. */
    fun engine(): MarmotInterface =
        nativeBoundary { name, args ->
            when (name) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "messages" -> history(args[2] as UInt?)
                "subscribeMessages" -> subscribe()
                else -> error("Unexpected call $name")
            }
        }

    /** The newest page holds only turns. The refusal appears on the next page once the reconnect lists the Stop. */
    private fun history(limit: UInt?): List<AppMessageRecordFfi> {
        if (limit != null) reads.add(limit)
        return when (limit) {
            null -> listOf(request)
            32u -> List(32) { turn }.also { firstHistory.countDown() }
            400u -> if (refusalAvailable.get()) listOf(refusal) else emptyList()
            else -> error("Unexpected history limit $limit")
        }
    }

    private fun subscribe(): MessagesSubscription {
        val eof = firstSubscription.getAndSet(false)
        return ScriptedStream.create(eof) {
            if (eof) {
                assertTrue(firstHistory.await(15, TimeUnit.SECONDS))
                emptyList()
            } else {
                refusalAvailable.set(true)
                List(31) { turn } + request
            }
        }
    }
}

/** A controllable native handle with no backing Rust object. */
internal class ScriptedStream private constructor() : MessagesSubscription(NoPointer) {
    private lateinit var read: () -> List<AppMessageRecordFfi>
    private var eof = false

    override fun snapshot(): List<AppMessageRecordFfi> = read()

    override suspend fun next(): MessageUpdateFfi? = if (eof) null else awaitCancellation()

    override fun close() = Unit

    companion object {
        /** Skip native handle initialization as in the timeline subscription tests. */
        fun create(
            eof: Boolean,
            read: () -> List<AppMessageRecordFfi>,
        ): ScriptedStream {
            val type = Class.forName("sun.misc.Unsafe")
            val field = type.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val allocate = type.getMethod("allocateInstance", Class::class.java)
            val stream = allocate.invoke(field.get(null), ScriptedStream::class.java) as ScriptedStream
            stream.eof = eof
            stream.read = read
            return stream
        }
    }
}
