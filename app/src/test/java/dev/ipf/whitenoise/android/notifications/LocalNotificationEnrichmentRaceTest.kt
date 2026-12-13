package dev.ipf.whitenoise.android.notifications

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.audio.awaitSignal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNotificationEnrichmentRaceTest : LocalNotificationPresenterConversationHarness() {
    /** Conversation opening cancels an avatar enrichment that writes after the dismissal cutoff. */
    @Test
    fun conversationDismissOwnsAvatarEnrichmentThatLandsAfterItsCutoff() {
        val conversation = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT, GROUP)
        val outcome =
            runEnrichmentRace(
                conversation = conversation,
                waiterSpec = CardLockWaitSpec(ConversationCardOp.DISMISS_CANCEL, conversation.tag, conversation.id),
                shortNpub = "npub1test",
                competing = { racingPresenter ->
                    runBlocking { racingPresenter.dismissConversationMessages(ACCOUNT, GROUP) }
                },
            )

        assertTrue(outcome.shown)
        assertTrue(outcome.competingResult)
        assertEquals(2, outcome.totalPostCount)
        assertEquals(2, outcome.targetPostCount)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /**
     * A deletion queued behind an in-flight avatar enrichment write removes the card once that write lands, while a
     * second account's card for the same conversation survives (#3323).
     */
    @Test
    fun deletionOwnsAvatarEnrichmentThatLandsWhileItWaits() {
        val conversation = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT, GROUP)
        val other = LocalNotificationFormatter.conversationDismissalKey(OTHER_ACCOUNT, GROUP)
        val otherUpdate = messageUpdate().copy(accountRef = OTHER_ACCOUNT)
        val outcome =
            runEnrichmentRace(
                conversation = conversation,
                waiterSpec = CardLockWaitSpec(ConversationCardOp.DISMISS_CANCEL, tag = conversation.tag),
                beforeRace = { racingPresenter ->
                    assertTrue(runBlocking { racingPresenter.show(otherUpdate, shortNpub = { "n" }) })
                },
                shortNpub = "n",
                competing = { racingPresenter ->
                    racingPresenter.reconcileConversationContent(ACCOUNT, GROUP, true) { id, _ -> id != "msg-a" }
                },
            )

        assertTrue(outcome.shown)
        assertEquals(3, outcome.totalPostCount)
        assertEquals(2, outcome.targetPostCount)
        assertTrue(manager.activeNotifications.none { it.tag == conversation.tag && it.id == conversation.id })
        assertTrue(manager.activeNotifications.any { it.tag == other.tag && it.id == other.id })
    }

    /** Runs one deterministic race between a paused second avatar-enrichment write and a queued [competing] action. */
    private fun <T> runEnrichmentRace(
        conversation: NotificationDismissalKey,
        waiterSpec: CardLockWaitSpec,
        beforeRace: (LocalNotificationPresenter) -> Unit = {},
        shortNpub: String,
        competing: (LocalNotificationPresenter) -> T,
    ): EnrichmentRaceOutcome<T> {
        val enrichmentReadyToWrite = CountDownLatch(1)
        val allowEnrichmentWrite = CountDownLatch(1)
        val enrichmentFinished = CountDownLatch(1)
        val waiterAwaitingLock = CountDownLatch(1)
        val postCounts = EnrichmentPostCounts()
        val racingPresenter =
            enrichmentRacingPresenter(
                targetTag = conversation.tag,
                postCounts = postCounts,
                readyToWrite = enrichmentReadyToWrite,
                allowWrite = allowEnrichmentWrite,
                finished = enrichmentFinished,
            )
        beforeRace(racingPresenter)
        ConversationCardPostSynchronizer.testHook =
            ConversationCardRaceFixture.onAwaitingLockHook(waiterSpec) { waiterAwaitingLock.countDown() }
        val shown =
            runBlocking {
                racingPresenter.show(
                    messageUpdate(),
                    conversationAvatarUrl = "https://example.com/general.png",
                    shortNpub = { shortNpub },
                )
            }
        var worker: RaceWorker<T>? = null
        var failure: Throwable? = null
        try {
            check(shown) { "Expected initial presenter.show to post before enrichment wait" }
            enrichmentReadyToWrite.awaitSignal()
            worker = ConversationCardRaceFixture.startWorker { competing(racingPresenter) }
            waiterAwaitingLock.awaitSignal()
            allowEnrichmentWrite.countDown()
            enrichmentFinished.awaitSignal()
        } catch (throwable: Throwable) {
            failure = throwable
        } finally {
            allowEnrichmentWrite.countDown()
        }
        try {
            val competingResult = worker?.let { Result.success(it.awaitResult()) }
            failure?.let { throw it }
            return EnrichmentRaceOutcome(
                shown = shown,
                totalPostCount = postCounts.total.get(),
                targetPostCount = postCounts.target.get(),
                competingResult = checkNotNull(competingResult).getOrThrow(),
            )
        } finally {
            ConversationCardPostSynchronizer.testHook = null
        }
    }

    private fun enrichmentRacingPresenter(
        targetTag: String,
        postCounts: EnrichmentPostCounts,
        readyToWrite: CountDownLatch,
        allowWrite: CountDownLatch,
        finished: CountDownLatch,
    ): LocalNotificationPresenter =
        LocalNotificationPresenter(
            context = context,
            groupReconciliation = {},
            notificationPoster = { _, tag, id, notification ->
                postCounts.total.incrementAndGet()
                if (tag == targetTag && postCounts.target.incrementAndGet() == 2) {
                    readyToWrite.countDown()
                    allowWrite.awaitSignal()
                }
                manager.notify(tag, id, notification)
            },
            avatarBitmapResolver = { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) },
            enrichmentLauncher = { block ->
                Thread {
                    try {
                        runBlocking { block() }
                    } finally {
                        finished.countDown()
                    }
                }.start()
            },
            dismissalRetryDelay = {},
        )

    /** Builds one message whose avatar URL forces the detached enrichment lane. */
    private fun messageUpdate() =
        notificationUpdate(
            messageIdHex = "msg-a",
            notificationKey = "key",
            conversationKey = "conversation",
            previewText = "hello",
            timestampMs = 1_000L,
        )

    private data class EnrichmentPostCounts(
        val total: AtomicInteger = AtomicInteger(),
        val target: AtomicInteger = AtomicInteger(),
    )

    private data class EnrichmentRaceOutcome<T>(
        val shown: Boolean,
        val totalPostCount: Int,
        val targetPostCount: Int,
        val competingResult: T,
    )

    private companion object {
        const val ACCOUNT = NotificationFixtureDefaults.ACCOUNT_REF
        const val OTHER_ACCOUNT = "account-b"
        const val GROUP = NotificationFixtureDefaults.GROUP_ID_HEX
    }
}
