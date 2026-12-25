package dev.ipf.whitenoise.android.media.sandbox

import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.audio.VoiceDurationCache
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.ui.settings.decodeStoredVideoPoster
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CountDownLatch

/** A preview on screen waits in line until its turn. These tests use the voice length, one of those previews. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, shadows = [BorrowedDescriptorStatShadow::class])
internal class AutomaticAvLineWaitTest : AutomaticMediaBindingTestBase() {
    private val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
    private val transport =
        IsolatedAutomaticAvTransport(context, "automatic_av", processWitnessFactory = context::processWitness)
    private val scope = CoroutineScope(Dispatchers.IO)
    private val file = java.io.File.createTempFile("av-line-wait-", ".bin")
    private val ahead = mutableListOf<AutomaticCall>()

    /** Sends every probe of the app through the scripted worker. */
    @Before
    fun installTransport() {
        file.writeBytes(byteArrayOf(1))
        IsolatedMediaDecoder.installTestTransport(transport)
    }

    /** Ends every caller a failed assertion left behind. */
    @After
    fun removeTransport() {
        scope.cancel()
        ahead.forEach { it.interruptAndJoin() }
        context.dieAll()
        transport.close()
        IsolatedMediaDecoder.installTestTransport(null)
        file.delete()
    }

    /**
     * Two operations ahead each stay within their own time limit, but together they outlast the limit a request
     * with a deadline has for waiting in line. The preview behind them is still on screen, so it is decoded.
     */
    @Test
    fun aPreviewIsStillDecodedAfterALongWaitInLine() {
        repeat(2) {
            ahead += startAutomatic { transport.serialized { Thread.sleep(AHEAD_MS) } }
            Thread.sleep(ARRIVAL_GAP_MS)
        }
        val length = voiceLength()

        val worker = context.poll(3 * AHEAD_MS)
        assertNotNull("The preview left the line and was never decoded", worker)
        deliverAutomaticReply(checkNotNull(worker), success = true)

        assertEquals(LENGTH_MS, runBlocking { withTimeout(JOIN_MS) { length.await() } })
    }

    /** A preview that leaves the screen while it waits gives up its place, so no worker starts for it. */
    @Test
    fun aPreviewThatLeftTheScreenIsNotDecoded() {
        val ends = CountDownLatch(1)
        ahead += startAutomatic { transport.serialized { ends.await() } }
        awaitInLine(0)
        val length = voiceLength()
        awaitInLine(1)

        length.cancel()
        ends.countDown()

        assertNull("Nobody is waiting for this preview", context.poll(NO_WORKER_MS))
        runBlocking { withTimeout(JOIN_MS) { length.join() } }
    }

    /** A worker that never answers loses its turn at its own limit, and the next preview gets a new worker. */
    @Test
    fun aStuckWorkerDoesNotHoldTheLine() {
        val stuck = voiceLength()
        val first = checkNotNull(context.poll(JOIN_MS)) { "The first preview was never decoded" }
        val next = voiceLength()
        awaitInLine(1)

        assertEquals(0, runBlocking { withTimeout(2 * MediaDecodePolicy.DEADLINE_MS) { stuck.await() } })
        first.remote.die()
        deliverAutomaticReply(awaitNextBinding(context, transport), success = true)

        assertEquals(LENGTH_MS, runBlocking { withTimeout(JOIN_MS) { next.await() } })
    }

    /**
     * The worker ahead takes longer to close than one turn lasts. The preview behind it steps aside for a request
     * with a time limit, keeps its place, and is decoded once that worker is gone.
     */
    @Test
    fun aPreviewKeepsItsPlaceWhileTheWorkerAheadCloses() {
        val stuck = voiceLength()
        val closing = checkNotNull(context.poll(JOIN_MS)) { "The first preview was never decoded" }
        val next = voiceLength()
        awaitInLine(1)
        assertEquals(0, runBlocking { withTimeout(2 * MediaDecodePolicy.DEADLINE_MS) { stuck.await() } })
        awaitInLine(0)

        val sending = CountDownLatch(1)
        val sent = CountDownLatch(1)
        ahead +=
            startAutomatic {
                transport.serialized {
                    sending.countDown()
                    sent.await()
                }
            }
        val turn = sending.await(MediaDecodePolicy.DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertTrue("Sending must get its turn while the worker ahead closes", turn)
        awaitInLine(1)
        closing.remote.die()
        sent.countDown()
        deliverAutomaticReply(awaitNextBinding(context, transport), success = true)

        assertEquals(LENGTH_MS, runBlocking { withTimeout(JOIN_MS) { next.await() } })
    }

    /** A video row that scrolled away in Manage storage gives up its place, as a message in a chat does. */
    @Test
    fun aStorageRowThatLeftTheScreenIsNotDecoded() {
        val ends = CountDownLatch(1)
        ahead += startAutomatic { transport.serialized { ends.await() } }
        awaitInLine(0)
        val row = scope.async { decodeStoredVideoPoster { file } }
        awaitInLine(1)

        row.cancel()
        ends.countDown()

        assertNull("Nobody is waiting for this row", context.poll(NO_WORKER_MS))
        runBlocking { withTimeout(JOIN_MS) { row.join() } }
    }

    /**
     * Every place that decodes for a tile on screen says how long the result is wanted. A new caller must do so too, or
     * be added to [TIME_LIMITED_CALLS] with the reason why it keeps the time limit.
     */
    @Test
    fun everyTileOnScreenKeepsItsPlace() {
        val root = mainSourceFile()
        val timeLimited =
            appMainKotlinFiles().flatMap { file ->
                val source = file.readText()
                PROBE_CALL
                    .findAll(source)
                    .filterNot { call -> source.passesWanted(call.range.last) }
                    .map { call -> "${file.toRelativeString(root)} ${call.groupValues[1]}" }
                    .toList()
            }

        assertEquals(TIME_LIMITED_CALLS.keys.toList(), timeLimited)
    }

    /** Whether the call whose arguments open at [open] names `wanted` or passes it as the trailing lambda. */
    private fun String.passesWanted(open: Int): Boolean {
        val arguments = kotlinBlockFrom(open, "probe arguments", opening = '(', closing = ')')
        return Regex("""\bwanted\b(?!\s*=\s*null)""").containsMatchIn(arguments) ||
            startsWith(" {", open + arguments.length)
    }

    /** Asks for the length of a voice message on screen, as its bubble does. */
    private fun voiceLength() = scope.async { VoiceDurationCache().probeOrGet(file, "voice", null) }

    /** Returns once the lane is held and [count] requests wait behind its holder. */
    private fun awaitInLine(count: Int) {
        val lane = transport.field("lane")
        val deadline =
            System.nanoTime() +
                java.util.concurrent.TimeUnit.MILLISECONDS
                    .toNanos(JOIN_MS)
        while (lane.field("held") != true || (lane.field("line") as Collection<*>).size != count) {
            check(System.nanoTime() < deadline) { "The line never had $count waiting" }
            Thread.sleep(1)
        }
    }

    /** Reads one private field of this fixture owner. */
    private fun Any.field(name: String): Any {
        val field = javaClass.getDeclaredField(name).apply { isAccessible = true }
        return checkNotNull(field.get(this))
    }

    private companion object {
        const val AHEAD_MS = MediaDecodePolicy.DEADLINE_MS * 5 / 8
        const val ARRIVAL_GAP_MS = 100L
        const val NO_WORKER_MS = 1_000L
        const val JOIN_MS = 5_000L
        const val LENGTH_MS = 1_000

        /** A probe of the decoder, or of one of the two functions that hand `wanted` on to it. */
        val PROBE_CALL =
            Regex(
                """(?:\bIsolatedMediaDecoder\s*\.\s*(?=probe)|""" +
                    """(?<!fun )\b(?=probeVideoPoster\b|pendingVideoPosterFrame\b))(\w+)\(""",
            )

        /** The calls that keep the time limit, in path order, with the reason. */
        val TIME_LIMITED_CALLS =
            mapOf(
                "media/MediaPipeline.kt probe" to "Reads the size of a video for its upload.",
                "media/sandbox/RawAvPausedPoster.kt probeUriAt" to "Shows the frame a paused player was moved to.",
                "media/sandbox/RawAvPlaybackEngine.kt probeUri" to "Prepares playback, which reports its own failure.",
                "state/ConversationControllerMediaCacheKeys.kt pendingVideoPosterFrame" to
                    "Fills the cache after a send. The sent tile asks for its own poster.",
            )
    }
}
