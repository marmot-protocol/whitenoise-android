package dev.ipf.whitenoise.android.notifications

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.awaitCondition
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Executes [NotificationActionReceiver.onReceive] through a real broadcast
 * dispatch: a valid action must land as durable WorkManager work and the
 * receiver must finish its async result inside the broadcast deadline, while
 * malformed or unauthorized input enqueues nothing.
 *
 * The receiver's `goAsync()` handoff requires a framework-provided pending
 * result, so every dispatch goes through `Context.sendBroadcast` rather than a
 * direct `onReceive` call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationActionReceiverTest {
    private lateinit var application: WhiteNoiseApplication

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
        seedNotificationReplyCipherForTests()
        application.appState.setAppLockScreenVisibleForTest(false)
        ShadowToast.reset()
    }

    /**
     * The framework PendingResult offers no completion observability under
     * Robolectric, so pending-result completion is proven through the
     * orchestration seam with an injected finish: exactly one finish on
     * success, on a throwing enqueue, and when the enqueue overruns the
     * receiver budget.
     */
    @Test
    fun orchestrationFinishesExactlyOnceOnSuccessFailureAndDeadline() {
        val receiver = NotificationActionReceiver()
        val action = testNotificationAction(NotificationActionKind.MARK_READ)
        val intent = markReadIntent(action)

        val successFinishes =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        receiver.launchActionOrchestration(
            appContext = application,
            action = action,
            intent = intent,
            finish = { successFinishes.incrementAndGet() },
            dispatchAction = {},
        )
        awaitFinishCount("a successful enqueue must finish the pending result", successFinishes)

        val failureFinishes =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        receiver.launchActionOrchestration(
            appContext = application,
            action = action,
            intent = intent,
            finish = { failureFinishes.incrementAndGet() },
            dispatchAction = { error("enqueue exploded") },
        )
        awaitFinishCount("a throwing enqueue must still finish the pending result", failureFinishes)

        val deadlineFinishes =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        receiver.launchActionOrchestration(
            appContext = application,
            action = action,
            intent = intent,
            finish = { deadlineFinishes.incrementAndGet() },
            budgetMs = 50L,
            dispatchAction = { kotlinx.coroutines.awaitCancellation() },
        )
        awaitFinishCount("an overrunning enqueue must finish at the receiver budget", deadlineFinishes)
        assertEquals(1, successFinishes.get())
        assertEquals(1, failureFinishes.get())
    }

    /** Validation finishing past the monotonic deadline never dispatches even before the watchdog wakes. */
    @Test
    fun expiredTokenValidationNeverDispatchesEvenBeforeWatchdogFires() {
        val receiver = NotificationActionReceiver()
        val action = testNotificationAction(NotificationActionKind.MARK_READ)
        val finishes = AtomicInteger(0)
        val dispatched = AtomicBoolean(false)
        val clockNanos = AtomicLong(1_000L)
        val budgetMs = 60_000L

        receiver.launchInboundActionOrchestration(
            appContext = application,
            intent = markReadIntent(action),
            finish = { finishes.incrementAndGet() },
            budgetMs = budgetMs,
            parseAction = { _, _ ->
                // Advance the monotonic clock past the deadline while the 60s watchdog is still asleep.
                clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(budgetMs))
                action
            },
            dispatchAction = { dispatched.set(true) },
            monotonicClockNanos = clockNanos::get,
        )
        awaitFinishCount("expired validation must finish immediately without waiting on the watchdog", finishes)
        assertEquals(1, finishes.get())
        assertFalse("action dispatch must not execute once monotonic deadline elapsed", dispatched.get())
    }

    /** The orchestration runs on real Default threads, so this waits for its finish callback. */
    private fun awaitFinishCount(
        description: String,
        finishes: java.util.concurrent.atomic.AtomicInteger,
    ) {
        awaitCondition(description) {
            org.robolectric.Shadows
                .shadowOf(android.os.Looper.getMainLooper())
                .idle()
            finishes.get() == 1
        }
        check(finishes.get() == 1) { description }
    }

    @Test
    fun aValidMarkReadBroadcastEnqueuesOneDurableUniqueWorkAndFinishes() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.MARK_READ)

            dispatch(markReadIntent(action))

            awaitWorkerCondition("mark-read work must be enqueued within the broadcast deadline") {
                unfinishedUniqueWork(NotificationMarkReadWorker.notificationMarkReadWorkName(action)) == 1
            }
        }

    @Test
    fun aRepeatedMarkReadBroadcastKeepsTheExistingWork() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.MARK_READ)

            dispatch(markReadIntent(action))
            dispatch(markReadIntent(action))

            awaitWorkerCondition("repeated broadcasts must coalesce into one durable work item") {
                unfinishedUniqueWork(NotificationMarkReadWorker.notificationMarkReadWorkName(action)) == 1
            }
        }

    /** Mark read is rejected before WorkManager enqueues anything while App Lock is active. */
    @Test
    fun aMarkReadBroadcastUnderAppLockIsRefusedAndNotQueued() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(true)
            val action = testNotificationAction(NotificationActionKind.MARK_READ)

            dispatch(markReadIntent(action))

            assertEquals(0, allReceiverWorkCount())
            assertEquals(
                application.getString(R.string.notification_mark_read_app_unlock_required),
                ShadowToast.getTextOfLatestToast(),
            )
        }

    @Test
    fun aBroadcastWithoutTargetExtrasEnqueuesNothing() =
        runTest {
            val bare =
                Intent(NotificationActions.ACTION_MARK_READ)
                    .setClass(application, NotificationActionReceiver::class.java)

            dispatch(bare)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun anUnknownActionNameIsIgnored() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val intent = markReadIntent(action).setAction("dev.ipf.whitenoise.android.action.UNRELATED")

            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun aReplyBroadcastWithoutRemoteInputEnqueuesNothing() =
        runTest {
            // The app lock would defer a reply before RemoteInput is read, so
            // release it for the reply paths.
            application.appState.setAppLockScreenVisibleForTest(false)
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = signedActionIntent(action, NotificationActionKind.REPLY)

            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun aReplyBroadcastWithTextEnqueuesDurableReplyWork() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(false)
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = signedActionIntent(action, NotificationActionKind.REPLY)
            addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "hello from the shade")

            dispatch(intent)

            awaitWorkerCondition("the reply must be persisted as WorkManager work") {
                replyWorkCount() == 1
            }
        }

    /** An over-limit reply is refused with its own notice before any work is queued. */
    @Test
    fun anOverLimitReplyIsRefusedBeforeItIsQueued() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(false)
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = signedActionIntent(action, NotificationActionKind.REPLY)
            // Emoji, so the reply is also larger than WorkManager accepts as input.
            addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "\uD83D\uDE00".repeat(8_001))

            dispatch(intent)

            val notice = application.getString(R.string.toast_message_too_long)
            // The card restore retries in real time before the toast, so wait off the virtual clock.
            pumpingMainLooper {
                withTimeout(10_000L) {
                    while (ShadowToast.getTextOfLatestToast() != notice) delay(10L)
                }
            }
            assertEquals(0, replyWorkCount())
        }

    /**
     * Under App Lock a refused reply is read so that it can be kept as a draft (#5977). An over-limit one is still
     * never stored, and its notice names the length, because unlocking would not make it sendable.
     */
    @Test
    fun anOverLimitReplyUnderAppLockIsRefusedForItsLengthAndNotQueued() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(true)
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = signedActionIntent(action, NotificationActionKind.REPLY)
            addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "\uD83D\uDE00".repeat(8_001))

            dispatch(intent)

            val notice = application.getString(R.string.toast_message_too_long)
            // The card restore retries in real time before the toast, so wait off the virtual clock.
            pumpingMainLooper {
                withTimeout(10_000L) {
                    while (ShadowToast.getTextOfLatestToast() != notice) delay(10L)
                }
            }
            assertEquals(0, replyWorkCount())
        }

    @Test
    fun aReactionChoiceOutsideTheConfiguredAllowlistIsRejected() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(false)
            val action = testNotificationAction(NotificationActionKind.REACT)
            val intent = signedActionIntent(action, NotificationActionKind.REACT)
            addRemoteInputResults(intent, NotificationActions.KEY_REACTION_CHOICE, "🚀")

            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun anAllowedReactionChoiceEnqueuesOneUniqueReactionWork() =
        runTest {
            application.appState.setAppLockScreenVisibleForTest(false)
            val action = testNotificationAction(NotificationActionKind.REACT)
            val intent = signedActionIntent(action, NotificationActionKind.REACT)
            addRemoteInputResults(intent, NotificationActions.KEY_REACTION_CHOICE, "👍")

            dispatch(intent)

            awaitWorkerCondition("the reaction must be persisted as unique WorkManager work") {
                unfinishedUniqueWork(NotificationReactionWorker.notificationReactionWorkName(action)) == 1
            }
        }

    @Test
    fun anUnsignedActionBroadcastIsRejectedBeforeGoAsync() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = Intent()
            NotificationActions.applyToIntent(intent, NotificationActionKind.REPLY, actionTarget(action))
            intent.setClass(application, NotificationActionReceiver::class.java)
            addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "unsigned spoof")

            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun aTamperedFillInOnASignedReplyBroadcastIsRejected() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val mutations: List<Intent.() -> Unit> =
                listOf(
                    { putExtra("dev.ipf.whitenoise.android.extra.ACCOUNT_REF", "victim-account") },
                    { putExtra("dev.ipf.whitenoise.android.extra.GROUP_ID_HEX", "ff".repeat(32)) },
                    { putExtra("dev.ipf.whitenoise.android.extra.MESSAGE_ID_HEX", "ee".repeat(32)) },
                    { putExtra("dev.ipf.whitenoise.android.extra.NOTIFICATION_TAG", "victim-account|group") },
                    { putExtra("dev.ipf.whitenoise.android.extra.NOTIFICATION_ID", action.notificationId + 1) },
                    { putExtra("dev.ipf.whitenoise.android.extra.INLINE_REACTION_CHOICES", true) },
                    { putExtra("dev.ipf.whitenoise.android.extra.REACTION", "👍") },
                    { data = Uri.parse("whitenoise-notify://action/reply/other-tag") },
                    { setAction(NotificationActions.ACTION_MARK_READ) },
                )

            mutations.forEach { mutate ->
                val intent = signedActionIntent(action, NotificationActionKind.REPLY)
                addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "injected reply")
                intent.mutate()
                dispatch(intent)
            }

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun aRevokedActionTokenRejectsPreviouslySignedBroadcast() =
        runTest {
            val tokens = NotificationTapTokens.create(application)
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val intent = signedActionIntent(action, NotificationActionKind.REPLY)
            addRemoteInputResults(intent, NotificationActions.KEY_TEXT_REPLY, "stale reply")

            tokens.removeAction(action.notificationTag)
            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun signingOutRevokesAccountActionTokens() =
        runTest {
            val tokens = NotificationTapTokens.create(application)
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val intent = markReadIntent(action)

            tokens.removeAccount(action.target.accountRef)
            dispatch(intent)

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun anUnreadableParcelableExtraIsDroppedWithoutCrashing() =
        runTest {
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val intent =
                markReadIntent(action).apply {
                    putExtra("untrusted_parcelable", ThrowingParcelable())
                }
            val parcel = Parcel.obtain()
            val parceled =
                try {
                    intent.writeToParcel(parcel, 0)
                    parcel.setDataPosition(0)
                    Intent.CREATOR.createFromParcel(parcel)
                } finally {
                    parcel.recycle()
                }

            NotificationActionReceiver().onReceive(application, parceled)
            pumpingMainLooper { delay(50L) }

            assertEquals(0, allReceiverWorkCount())
        }

    @Test
    fun interactionFactoryKeepsFlagMutableStrictlyOnSignedReply() {
        val tokens = NotificationTapTokens.create(application)
        val factory = NotificationInteractionFactory(application, tokens)
        val target = actionTarget(testNotificationAction(NotificationActionKind.REPLY))

        val replyFlags = shadowOf(factory.replyNotificationAction(target, listOf("👍")).actionIntent).flags
        val markReadFlags = shadowOf(factory.markReadNotificationAction(target).actionIntent).flags
        val reactFlags = shadowOf(factory.reactionPendingIntent(target, "👍")).flags

        assertTrue(replyFlags and PendingIntent.FLAG_MUTABLE != 0)
        assertEquals(0, markReadFlags and PendingIntent.FLAG_MUTABLE)
        assertTrue(markReadFlags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(0, reactFlags and PendingIntent.FLAG_MUTABLE)
        assertTrue(reactFlags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertFalse(shadowOf(factory.markReadNotificationAction(target).actionIntent).isBroadcast.not())
    }

    /** Changing, removing, or adding the read-through extra breaks the signature; actions without it stay valid. */
    @Test
    fun readThroughMessageIdIsBoundByActionSignature() {
        val tokens = NotificationTapTokens.create(application)
        val withReadThrough =
            testNotificationAction(NotificationActionKind.MARK_READ).copy(readThroughMessageIdHex = "cc".repeat(32))
        val signedWith = markReadIntent(withReadThrough)
        assertEquals(
            "cc".repeat(32),
            NotificationActions.parse(signedWith, tokens::isValidAction)?.readThroughMessageIdHex,
        )

        val tampered = Intent(signedWith).putExtra(NotificationActions.EXTRA_READ_THROUGH_MESSAGE_ID, "dd".repeat(32))
        assertEquals(null, NotificationActions.parse(tampered, tokens::isValidAction))

        val stripped = Intent(signedWith).apply { removeExtra(NotificationActions.EXTRA_READ_THROUGH_MESSAGE_ID) }
        assertEquals(null, NotificationActions.parse(stripped, tokens::isValidAction))

        val withoutReadThrough = testNotificationAction(NotificationActionKind.MARK_READ)
        val signedWithout = markReadIntent(withoutReadThrough)
        val parsedWithout = NotificationActions.parse(signedWithout, tokens::isValidAction)
        assertTrue(parsedWithout != null)
        assertEquals(null, parsedWithout?.readThroughMessageIdHex)

        val injected =
            Intent(signedWithout).putExtra(NotificationActions.EXTRA_READ_THROUGH_MESSAGE_ID, "cc".repeat(32))
        assertEquals(null, NotificationActions.parse(injected, tokens::isValidAction))
    }

    /**
     * Delivers [intent] as a real broadcast and pumps until the receiver's
     * `goAsync` scope has had a chance to run its enqueue work off-thread.
     */
    private suspend fun dispatch(intent: Intent) {
        application.sendBroadcast(intent)
        // Give the receiver's Default-dispatcher enqueue path time to run;
        // negative assertions re-check after this bounded settle.
        pumpingMainLooper { kotlinx.coroutines.delay(150L) }
    }

    private fun markReadIntent(action: NotificationAction): Intent =
        signedActionIntent(
            action = action,
            kind = NotificationActionKind.MARK_READ,
        )

    private fun signedActionIntent(
        action: NotificationAction,
        kind: NotificationActionKind,
        acceptsInlineReactionChoices: Boolean = false,
        directReaction: String? = null,
    ): Intent {
        val target = actionTarget(action)
        val signature =
            NotificationTapTokens.create(application).actionSignatureFor(
                kind = kind,
                actionTarget = target,
                acceptsInlineReactionChoices = acceptsInlineReactionChoices,
                directReaction = directReaction,
            )
        val intent = Intent()
        NotificationActions.applyToIntent(
            intent,
            kind,
            target,
            acceptsInlineReactionChoices = acceptsInlineReactionChoices,
            directReaction = directReaction,
            signature = signature,
        )
        return intent.setClass(application, NotificationActionReceiver::class.java)
    }

    private fun actionTarget(action: NotificationAction) =
        NotificationActionTarget(
            target = action.target,
            notificationTag = action.notificationTag,
            notificationId = action.notificationId,
            readThroughMessageIdHex = action.readThroughMessageIdHex,
        )

    private fun addRemoteInputResults(
        intent: Intent,
        key: String,
        value: String,
    ) {
        val results = Bundle().apply { putCharSequence(key, value) }
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(key).build()),
            intent,
            results,
        )
    }

    private fun unfinishedUniqueWork(name: String): Int =
        WorkManager
            .getInstance(application)
            .getWorkInfosForUniqueWork(name)
            .get()
            .count { !it.state.isFinished }

    private fun replyWorkCount(): Int =
        WorkManager
            .getInstance(application)
            .getWorkInfosByTag(NotificationReplyWorker::class.java.name)
            .get()
            .size

    private fun allReceiverWorkCount(): Int =
        listOf(
            NotificationMarkReadWorker::class.java.name,
            NotificationReactionWorker::class.java.name,
            NotificationReplyWorker::class.java.name,
        ).sumOf { tag ->
            WorkManager
                .getInstance(application)
                .getWorkInfosByTag(tag)
                .get()
                .size
        }
}

private class ThrowingParcelable : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) = Unit

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<ThrowingParcelable> =
            object : Parcelable.Creator<ThrowingParcelable> {
                override fun createFromParcel(source: Parcel): ThrowingParcelable = throw BadParcelableException("bad")

                override fun newArray(size: Int): Array<ThrowingParcelable?> = arrayOfNulls(size)
            }
    }
}
