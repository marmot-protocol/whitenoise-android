package dev.ipf.whitenoise.android.media.sandbox

import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Spend the first turn in bind, before the worker can receive either descriptor. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, shadows = [BorrowedDescriptorStatShadow::class])
internal class AutomaticAvStartupRetryTest : AutomaticMediaBindingTestBase() {
    private var slowStarts = 1
    private var publishTimeout = CountDownLatch(0)
    private val context =
        BindingFixture(
            ApplicationProvider.getApplicationContext(),
            connect = false,
            reply = false,
            beforeBind = {
                if (slowStarts-- > 0) {
                    publishTimeout.await()
                    ShadowSystemClock.advanceBy(Duration.ofMillis(MediaDecodePolicy.DEADLINE_MS))
                }
            },
        )
    private val transport = IsolatedAutomaticAvTransport(context, processWitnessFactory = context::processWitness)
    private val file = File.createTempFile("av-start-", ".bin").apply { writeBytes(byteArrayOf(1)) }
    private val scope = MediaTrustDomain.Conversation("a", "c")
    private val domain = checkNotNull(AutomaticAvDomain.received(scope, "a".repeat(64)))
    private val calls = mutableListOf<AutomaticCall>()

    /** Release any held worker even when a regression leaves a probe in the lane. */
    @After
    fun release() {
        calls.forEach { it.interruptAndJoin() }
        context.dieAll()
        transport.close()
        stopAutomaticObserver(transport)
        file.delete()
    }

    /** A late connection can identify the old worker for retirement but cannot receive input. */
    private fun retireLateConnection(beforeRelease: () -> Unit = {}) {
        val old = context.next()
        awaitExchangeEnded(transport)
        old.connection.onServiceConnected(context.component, old.remote)
        assertTrue(old.remote.retired.await(2, TimeUnit.SECONDS))
        assertEquals(0, old.remote.requests)
        beforeRelease()
        old.remote.die()
    }

    /** Complete a new binding and answer its only request. */
    private fun answer(success: Boolean = true) {
        val next = awaitNextBinding(context, transport)
        next.connection.onServiceConnected(context.component, next.remote)
        deliverAutomaticReply(next, success, retirementTransport = transport)
    }

    /** Start one on-screen row, retaining the original caller through any retry. */
    private fun row(
        poster: Boolean = false,
        wanted: () -> Boolean = { true },
    ) = startAutomatic { transport.requests.probe(file, 1, poster, if (poster) domain else null, wanted) }
        .also { calls += it }

    /** One voice request survives a late connection without the bubble having to ask again. */
    @Test
    fun voiceLengthSurvivesLateConnection() {
        val voice = row()
        retireLateConnection()
        answer()
        voice.join()
        assertEquals(1000L, (voice.result.get() as MediaProbe).durationMs)
    }

    /** A trusted video probe also returns to the same caller after its first worker times out. */
    @Test
    fun videoProbeSurvivesLateConnection() {
        val video = row(poster = true)
        retireLateConnection()
        answer()
        video.join()
        assertEquals(1000L, (video.result.get() as MediaProbe).durationMs)
    }

    /** After two missed starts a different row can take the next turn. */
    @Test
    fun retryIsBounded() {
        slowStarts = 2
        val voice = row()
        retireLateConnection()
        retireLateConnection()
        voice.join()
        assertNull(voice.result.get())
        val next = row()
        answer()
        next.join()
        assertEquals(1000L, (next.result.get() as MediaProbe).durationMs)
    }

    /** A decoder's negative answer is final even if the row is still visible. */
    @Test
    fun refusalDoesNotRetry() {
        slowStarts = 0
        val voice = row()
        answer(success = false)
        voice.join()
        assertNull(voice.result.get())
        assertEquals(1, context.bindings.size)
    }

    /** Losing the row during retirement must not bind a worker after the old process disappears. */
    @Test
    fun leavingTheScreenEndsTheRetry() {
        val visible = AtomicBoolean(true)
        val video = row(poster = true) { visible.get() }
        retireLateConnection { visible.set(false) }
        video.join()
        assertNull(video.result.get())
        assertEquals(1, context.bindings.size)
    }

    /** The retry belongs to the original session even if the new account has the same file. */
    @Test
    fun switchingAccountsEndsTheRetry() {
        val voice = row()
        retireLateConnection { transport.activateSession() }
        voice.join()
        assertNull(voice.result.get())
        assertEquals(1, context.bindings.size)
    }

    /** A late READY may identify the retiring process but cannot admit a file on the expired ticket. */
    @Test
    fun identityWaitCanTimeOutBeforeDispatch() {
        slowStarts = 0
        context.holdIdentity = true
        val voice = row()
        val old = context.next()
        old.connection.onServiceConnected(context.component, old.remote)
        assertTrue(old.remote.identityRequested.await(2, TimeUnit.SECONDS))
        assertTrue(old.remote.retired.await(MediaDecodePolicy.DEADLINE_MS + 2000, TimeUnit.MILLISECONDS))
        assertEquals(0, old.remote.requests)
        context.holdIdentity = false
        old.remote.deliverIdentity()
        old.remote.die()
        answer()
        voice.join()
        assertEquals(1000L, (voice.result.get() as MediaProbe).durationMs)
    }

    /** Both visible files return to their original callers after a missed shared start. */
    @Test
    fun bothFilesOfALatePairGetOneIndependentTurn() = exercisePair()

    /** The follower waits on a real latch. Keep the leader in bind beyond the original wait, inside the grace. */
    @Test
    fun followerReceivesTimeoutAfterItsOriginalDeadline() {
        publishTimeout = CountDownLatch(1)
        exercisePair { follower ->
            awaitTimedWait(follower.thread)
            follower.thread.join(MediaDecodePolicy.DEADLINE_MS + MediaDecodePolicy.RETRY_RESERVE_MS / 4)
            assertTrue("Follower abandoned the shared result before publication", follower.thread.isAlive)
        }
    }

    /** Queue both wanted rows before admission and release the shared bind only after [beforeTimeout]. */
    private fun exercisePair(beforeTimeout: (AutomaticCall) -> Unit = {}) {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        calls +=
            startAutomatic {
                transport.serialized {
                    held.countDown()
                    release.await()
                }
            }
        assertTrue(held.await(2, TimeUnit.SECONDS))
        val leader = row(poster = true).also { awaitQueued(it) }
        val follower = row(poster = true).also { awaitQueued(it) }
        release.countDown()
        try {
            beforeTimeout(follower)
        } finally {
            publishTimeout.countDown()
        }
        retireLateConnection()
        answer()
        answer()
        listOf(leader, follower).forEach {
            it.join()
            assertEquals(1000L, (it.result.get() as MediaProbe).durationMs)
        }
        assertEquals(3, context.bindings.size)
    }

    /** Wanted callers wait without a time limit in the occupied lane. */
    private fun awaitQueued(call: AutomaticCall) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (call.thread.state != Thread.State.WAITING) {
            check(System.nanoTime() < deadline) { "The row never joined the queue" }
            Thread.yield()
        }
    }
}
