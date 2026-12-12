package dev.ipf.whitenoise.android.state

import android.app.Application
import android.os.Looper
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val HANDOFF_HANG_GUARD_MS = 60_000L

/** Exercises the production notification listener with an older correction held until a newer show registers. */
internal suspend fun assertNewerTypedUpdateRejectsOldCorrection(context: Application) {
    context.grantPostNotificationsPermission()
    val scenario = NotificationCorrectionHandoff(context)
    try {
        scenario.run()
    } finally {
        scenario.close()
    }
}

private class NotificationCorrectionHandoff(
    private val context: Application,
) {
    private val releaseFirstRead = CountDownLatch(1)
    private val firstWritten = CountDownLatch(1)
    private val correctionBeforeWrite = CountDownLatch(1)
    private val releaseCorrection = CountDownLatch(1)
    private val correctionFinished = CountDownLatch(1)
    private val newerRegistered = CountDownLatch(1)
    private val secondWritten = CountDownLatch(1)
    private val correctionClaimed = AtomicBoolean(false)
    private val newerSubmitted = AtomicBoolean(false)
    private val correctionThread = AtomicReference<Thread?>(null)
    private val workerFailure = AtomicReference<Throwable?>(null)
    private val writes = AtomicInteger(0)
    private val fixtureIdentity = randomHexId64()
    private val fixture =
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = fixtureIdentity,
            messageIdHex = fixtureIdentity,
            previewText = "**old fallback**",
            onDisplayName = { _, _ ->
                awaitWorkerRelease(releaseFirstRead, "release of the first profile read")
                "Alice"
            },
        )
    private val hook =
        conversationCardHook(
            onBarrier = { op, barrier, tag, id ->
                if (ownsCard(op, tag, id)) handleBarrier(barrier)
            },
            onLockReleased = { op, tag, id ->
                if (ownsCard(op, tag, id) && correctionThread.compareAndSet(Thread.currentThread(), null)) {
                    correctionFinished.countDown()
                }
            },
        )

    suspend fun run() {
        ConversationCardPostSynchronizer.testHook = hook
        fixture.bootstrap()
        awaitCheckpoint(firstWritten, "the first fallback write")
        assertEquals(1, writes.get())
        assertEquals(listOf("**old fallback**"), displayedMessages())

        releaseFirstRead.countDown()
        awaitCheckpoint(correctionBeforeWrite, "the older correction at its final write boundary")
        newerSubmitted.set(true)
        fixture.emitUpdate(
            fixture.update.copy(messageIdHex = "message-b", previewText = "newer", timestampMs = 1_983L),
        )
        awaitCheckpoint(newerRegistered, "registration of the newer typed update")
        releaseCorrection.countDown()
        awaitCheckpoint(correctionFinished, "the parked correction finishing its locked write attempt")
        awaitCheckpoint(secondWritten, "the newer notification write")

        assertEquals(listOf("**old fallback**", "newer"), displayedMessages())
        assertEquals(2, writes.get())
        throwWorkerFailure()
    }

    private fun displayedMessages(): List<String> {
        val key = fixture.notificationCardKey
        return checkNotNull(context.notifManager().activeCardFor(key.tag, key.id)).messagingTexts()
    }

    private fun handleBarrier(barrier: ConversationCardBarrier) {
        when (barrier) {
            ConversationCardBarrier.AFTER_REGISTER -> if (newerSubmitted.get()) newerRegistered.countDown()
            ConversationCardBarrier.BEFORE_WRITE ->
                if (writes.get() == 1 && correctionClaimed.compareAndSet(false, true)) {
                    correctionThread.set(Thread.currentThread())
                    correctionBeforeWrite.countDown()
                    awaitWorkerRelease(releaseCorrection, "release of the parked correction")
                }
            ConversationCardBarrier.AFTER_WRITE ->
                when (writes.incrementAndGet()) {
                    1 -> firstWritten.countDown()
                    2 -> secondWritten.countDown()
                    else -> Unit
                }
            else -> Unit
        }
    }

    private fun ownsCard(
        op: ConversationCardOp,
        tag: String,
        id: Int,
    ): Boolean =
        op == ConversationCardOp.SHOW_NOTIFY &&
            tag == fixture.notificationCardKey.tag &&
            id == fixture.notificationCardKey.id

    private fun awaitWorkerRelease(
        latch: CountDownLatch,
        checkpoint: String,
    ) {
        try {
            if (!latch.await(HANDOFF_HANG_GUARD_MS, TimeUnit.MILLISECONDS)) {
                throw AssertionError("Timed out waiting for $checkpoint")
            }
        } catch (failure: Throwable) {
            workerFailure.compareAndSet(null, failure)
            throw failure
        }
    }

    private suspend fun awaitCheckpoint(
        latch: CountDownLatch,
        checkpoint: String,
    ) {
        val completed =
            withTimeoutOrNull(HANDOFF_HANG_GUARD_MS) {
                while (latch.count > 0L) {
                    throwWorkerFailure()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
                true
            }
        throwWorkerFailure()
        if (completed != true) {
            throw AssertionError("Timed out waiting for $checkpoint; completed writes=${writes.get()}")
        }
    }

    private fun throwWorkerFailure() {
        workerFailure.get()?.let { throw AssertionError("Notification handoff worker failed", it) }
    }

    fun close() {
        releaseFirstRead.countDown()
        releaseCorrection.countDown()
        if (ConversationCardPostSynchronizer.testHook === hook) ConversationCardPostSynchronizer.testHook = null
        fixture.close()
    }
}
