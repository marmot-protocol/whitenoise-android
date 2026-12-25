package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.testProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A first post whose state cannot be read is withheld until a later read decides it, and is not lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationCandidateRetryTest : NotificationContentRetractionTestBase() {
    private val chatRead = AtomicReference<() -> ChatListRowFfi?> { null }
    private val timeline = AtomicReference<List<TimelineMessageRecordFfi>>(emptyList())
    private val gateRuns = AtomicInteger()
    private val productionDelays = notificationCandidateRetryDelaysMillis
    private val productionTimeout = notificationCandidateTimeoutMillis

    /** Retries often enough that a test decides when the read recovers. */
    @Before
    fun shortenRetries() {
        notificationCandidateRetryDelaysMillis = List(MANY_RETRIES) { RETRY_DELAY_MS }
    }

    /** Restores the production bounds. */
    @After
    fun restoreRetries() {
        notificationCandidateRetryDelaysMillis = productionDelays
        notificationCandidateTimeoutMillis = productionTimeout
    }

    /** Both messages of a chat whose read was stuck past the gate's budget post, in either order, once it returns. */
    @Test
    fun messagesBehindAStuckReadPostOnceItReturns() =
        withFixture { fixture ->
            val release = CountDownLatch(1)
            chatRead.set {
                release.await()
                null
            }
            notificationCandidateTimeoutMillis = STUCK_READ_BUDGET_MS
            try {
                fixture.emitUpdate(fixture.message(MESSAGE_ID, "first"))
                awaitGateRuns(1)
                fixture.emitUpdate(fixture.message(NEWER_ID, "second"))
                awaitGateRuns(2)
                assertFalse("nothing is posted while the state is unreadable", pumpFor(NO_POST_WINDOW_MS))
            } finally {
                release.countDown()
            }
            awaitMain("both messages") { cardMessages().sorted() == listOf("first", "second") }
        }

    /** A mention, whose card is separate, posts once its read recovers. */
    @Test
    fun aMentionPostsOnceReadable() =
        assertPostsOnceReadable(LocalNotificationFormatter.mentionDismissalKey(ACCOUNT_REF, GROUP_ID)) {
            it.copy(isMention = true)
        }

    /** A reaction, held by the unaccepted-invite check, posts once that check can be read. */
    @Test
    fun aReactionPostsOnceReadable() =
        assertPostsOnceReadable(LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)) {
            it.copy(reactionEmoji = "👍", reactedToPreview = "hello")
        }

    /** An admin change, held by the same check, posts once it can be read. */
    @Test
    fun anAdminChangePostsOnceReadable() =
        assertPostsOnceReadable(LocalNotificationFormatter.groupMembershipDismissalKey(ACCOUNT_REF, GROUP_ID)) {
            it.copy(trigger = NotificationTriggerFfi.MADE_ADMIN, messageIdHex = null)
        }

    /** An invitation needs no read, so an unreadable database does not delay it. */
    @Test
    fun anInvitationPostsWhileTheChatIsUnreadable() =
        withFixture { fixture ->
            chatRead.set { error("unreadable") }
            fixture.emitUpdate(
                fixture.update.copy(trigger = NotificationTriggerFfi.GROUP_INVITE, messageIdHex = null),
            )
            awaitMain("the invitation") { manager().activeNotifications.isNotEmpty() }
        }

    /** A message read while its state was unreadable never alerts. */
    @Test
    fun aMessageReadMeanwhileStaysSilent() =
        withFixture { fixture ->
            withheldMessage(fixture)
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            chatRead.set { readRow(marker = MESSAGE_ID) }
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("a read message must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** Opening the app ends the retry, as it ends every other queued post. */
    @Test
    fun openingTheAppEndsTheRetry() =
        withFixture { fixture ->
            withheldMessage(fixture)
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                fixture.appState.setAppInForeground(false)
            }
            chatRead.set { null }
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("a post from before the app was opened must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** A state that never becomes readable stays withheld, and its retries end. */
    @Test
    fun aStateThatStaysUnreadableIsGivenUp() =
        withFixture { fixture ->
            notificationCandidateRetryDelaysMillis = listOf(RETRY_DELAY_MS, RETRY_DELAY_MS)
            withheldMessage(fixture)
            awaitMain("the retries to end") { !fixture.retryPending() }
            chatRead.set { null }
            assertFalse("a candidate given up on must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** The push wake stays open for a waiting retry, and ends once the message has posted. */
    @Test
    fun aWaitingRetryHoldsThePushDrain() =
        withFixture { fixture ->
            val drained = fixture.appState.notificationDrainSequence
            val before = drained.get()
            withheldMessage(fixture)
            assertFalse(pumpFor(NO_POST_WINDOW_MS))
            assertEquals("the drain must wait for the retry", before, drained.get())
            chatRead.set { null }
            awaitMain("the drain to end") { drained.get() > before }
            assertTrue("the drain must not end before the post", cardActive())
        }

    /** At most 64 candidates wait at once, and each place given back can be taken again. */
    @Test
    fun atMostSixtyFourCandidatesWait() {
        val retries = NotificationCandidateRetries()
        repeat(MOST_WAITING) { assertTrue("place $it must be free", retries.tryAcquire()) }
        assertFalse("a further candidate must be refused", retries.tryAcquire())
        retries.release()
        assertTrue("a place given back must be free again", retries.tryAcquire())
        assertFalse("only one place was given back", retries.tryAcquire())
        repeat(MOST_WAITING) { retries.release() }
        assertFalse("a refused candidate must not count as waiting", retries.hasPending)
    }

    /** A repeated message that a notification profile lets through keeps that right until a retry posts it. */
    @Test
    fun aRepeatedMessageUnderAProfilePostsOnceReadable() =
        withFixture { fixture ->
            fixture.onMain {
                val profiles = fixture.appState.notificationProfiles
                val profile = testProfile("focus", allowMentions = false).copy(allowRepeatedMessages = true)
                assertTrue(profiles.save(profile) && profiles.turnOn("focus", null))
            }
            fixture.emitUpdate(fixture.message(OLDER_ID, "held back"))
            awaitGateRuns(1)
            assertFalse("the profile must hold the first message back", pumpFor(NO_POST_WINDOW_MS))
            chatRead.set { error("unreadable") }
            fixture.emitUpdate(fixture.message(MESSAGE_ID, "repeated"))
            awaitGateRuns(2)
            assertTrue("the repeated message must wait for a retry", fixture.retryPending())
            assertFalse("nothing is posted while unreadable", pumpFor(NO_POST_WINDOW_MS))
            chatRead.set { null }
            awaitMain("the repeated message") { cardMessages() == listOf("repeated") }
            awaitMain("the retry to end") { !fixture.retryPending() }
            fixture.emitUpdate(fixture.message(NEWER_ID, "after"))
            awaitGateRuns(3)
            pumpFor(NO_POST_WINDOW_MS)
            assertEquals("the late post must use the repeat up", listOf("repeated"), cardMessages())
        }

    /** Withholds one update of the kind [change] makes, then makes its chat readable and waits for [key]'s card. */
    private fun assertPostsOnceReadable(
        key: NotificationDismissalKey,
        change: (NotificationUpdateFfi) -> NotificationUpdateFfi,
    ) = withFixture { fixture ->
        chatRead.set { error("unreadable") }
        fixture.emitUpdate(change(fixture.message(MESSAGE_ID, "text")))
        awaitGateRuns(1)
        pumpFor(NO_POST_WINDOW_MS)
        assertEquals("nothing is posted while unreadable", 0, manager().activeNotifications.size)
        chatRead.set { null }
        awaitMain("the card") { manager().activeNotifications.any { it.tag == key.tag && it.id == key.id } }
    }

    /** Delivers the fixture message while its chat cannot be read. */
    private suspend fun withheldMessage(fixture: NotificationBootstrapTestFixture) {
        chatRead.set { error("unreadable") }
        fixture.emitUpdate(fixture.message(MESSAGE_ID, "text"))
        awaitGateRuns(1)
        assertFalse("an unreadable candidate must not post", cardActive())
    }

    /** Runs [block] on a started fixture whose chat row and timeline this test controls. */
    private fun withFixture(block: suspend (NotificationBootstrapTestFixture) -> Unit) =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                emitStartupNotification = false,
                onChatListRow = { _, _ -> chatRead.get()() },
                onTimelineMessages = { _, _ -> TimelinePageFfi(timeline.get(), false, false) },
                notificationFirstPostTimingObserver = { event ->
                    if (event.stage == NotificationFirstPostTimingStage.CandidateGateComplete) {
                        gateRuns.incrementAndGet()
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                block(fixture)
            }
        }

    /** Whether a withheld candidate still waits to be read again. */
    private fun NotificationBootstrapTestFixture.retryPending() = appState.notificationCandidateGate.retries.hasPending

    /** The fixture update as a message [id] saying [text]. */
    private fun NotificationBootstrapTestFixture.message(
        id: String,
        text: String,
    ) = update.copy(notificationKey = "message:$id", messageIdHex = id, previewText = text)

    /** The texts of the message card, oldest first. */
    private fun cardMessages(): List<String> =
        manager()
            .activeNotifications
            .firstOrNull { it.tag == cardKey.tag && it.id == cardKey.id }
            ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            ?.messages
            .orEmpty()
            .map { it.text.toString() }

    /** Waits until the gate has decided [count] first posts. */
    private suspend fun awaitGateRuns(count: Int) = awaitMain("$count gate runs") { gateRuns.get() >= count }

    /** Advances the main looper until [condition] holds, naming [what] when it never does. */
    private suspend fun awaitMain(
        what: String,
        condition: () -> Boolean,
    ) {
        val reached =
            runCatching {
                withTimeout(WAIT_MS) {
                    while (!condition()) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
            }
        assertTrue("timed out waiting for $what", reached.isSuccess)
    }

    private companion object {
        const val MANY_RETRIES = 1_000
        const val MOST_WAITING = 64
        const val RETRY_DELAY_MS = 20L
        const val STUCK_READ_BUDGET_MS = 100L
        const val WAIT_MS = 20_000L
    }
}
