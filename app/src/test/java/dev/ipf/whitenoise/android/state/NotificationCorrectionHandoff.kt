package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.core.app.NotificationCompat
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Bounds a hung handoff; elapsed time never releases a successful test step. */
private const val HANDOFF_HANG_GUARD_MS = 60_000L

/** Exercises the production notification listener with an older correction held until a newer show registers. */
internal suspend fun assertNewerTypedUpdateRejectsOldCorrection(context: Application) {
    shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    val scenario = NotificationCorrectionHandoff(context)
    try {
        scenario.run()
    } finally {
        scenario.close()
    }
}

/** Owns one uniquely identified card's barriers and reports worker failures to the test coroutine. */
private class NotificationCorrectionHandoff(
    private val context: Application,
) : ConversationCardTestHook {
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
    private val fixtureIdentity =
        UUID
            .randomUUID()
            .toString()
            .replace("-", "")
            .padEnd(64, '0')
    private val fixture =
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = fixtureIdentity,
            messageIdHex = fixtureIdentity,
            previewText = "**old fallback**",
            keepFirstPostContentDeadline = true,
            onDisplayName = { _, _ ->
                awaitWorkerRelease(releaseFirstRead, "release of the first profile read")
                "Alice"
            },
        )

    /** Advances only after each predecessor has signalled, retaining the original content and write-count checks. */
    suspend fun run() {
        ConversationCardPostSynchronizer.testHook = this
        fixture.bootstrap()
        awaitCheckpoint(firstWritten, "the first fallback write")
        assertEquals(1, writes.get())
        assertEquals(
            listOf("**old fallback**"),
            displayedMessages(),
        )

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

        assertEquals(
            listOf("**old fallback**", "newer"),
            displayedMessages(),
        )
        assertEquals(2, writes.get())
        throwWorkerFailure()
    }

    /** Reads this fixture's actual platform card, preserving the original message-content assertions. */
    private fun displayedMessages(): List<String> {
        val key = fixture.notificationCardKey
        val notification =
            context
                .getSystemService(NotificationManager::class.java)
                .activeNotifications
                .single { it.tag == key.tag && it.id == key.id }
                .notification
        val style =
            requireNotNull(
                NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification),
            )
        return style.messages.map { it.text.toString() }
    }

    /** Filters the process-wide hook before advancing or pausing this card's write sequence. */
    override fun onBarrier(
        op: ConversationCardOp,
        barrier: ConversationCardBarrier,
        notificationTag: String,
        notificationId: Int,
    ) {
        if (!ownsCard(op, notificationTag, notificationId)) return
        when (barrier) {
            ConversationCardBarrier.AFTER_REGISTER -> {
                if (newerSubmitted.get()) newerRegistered.countDown()
            }
            ConversationCardBarrier.BEFORE_WRITE -> {
                if (writes.get() == 1 && correctionClaimed.compareAndSet(false, true)) {
                    correctionThread.set(Thread.currentThread())
                    correctionBeforeWrite.countDown()
                    awaitWorkerRelease(releaseCorrection, "release of the parked correction")
                }
            }
            ConversationCardBarrier.AFTER_WRITE -> {
                when (writes.incrementAndGet()) {
                    1 -> firstWritten.countDown()
                    2 -> secondWritten.countDown()
                    else -> Unit
                }
            }
            else -> Unit
        }
    }

    /** Only the thread that parked the correction can signal that its locked attempt has finished. */
    override fun onLockReleased(
        op: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ) {
        if (
            ownsCard(op, notificationTag, notificationId) &&
            correctionThread.compareAndSet(Thread.currentThread(), null)
        ) {
            correctionFinished.countDown()
        }
    }

    /** Excludes notifications from other fixtures, including background work left on the shared hook. */
    private fun ownsCard(
        op: ConversationCardOp,
        tag: String,
        id: Int,
    ): Boolean =
        op == ConversationCardOp.SHOW_NOTIFY &&
            tag == fixture.notificationCardKey.tag &&
            id == fixture.notificationCardKey.id

    /** A timed-out or interrupted worker records its failure even if production catches the exception. */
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

    /** Pumps Robolectric's paused main looper while awaiting a named, card-scoped checkpoint. */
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

    /** Propagates background gate failures at every checkpoint and before the final assertion succeeds. */
    private fun throwWorkerFailure() {
        workerFailure.get()?.let { throw AssertionError("Notification handoff worker failed", it) }
    }

    /** Releases both blocking gates before detaching the hook and closing the fixture, including on failure. */
    fun close() {
        releaseFirstRead.countDown()
        releaseCorrection.countDown()
        if (ConversationCardPostSynchronizer.testHook === this) {
            ConversationCardPostSynchronizer.testHook = null
        }
        fixture.close()
    }
}
