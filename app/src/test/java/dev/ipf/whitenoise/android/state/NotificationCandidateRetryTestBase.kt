package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A started app whose chat row, timeline and mute state a test controls while a first post waits for a retry. */
internal abstract class NotificationCandidateRetryTestBase : NotificationContentRetractionTestBase() {
    protected val chatRead = AtomicReference<() -> ChatListRowFfi?> { null }
    protected val timeline = AtomicReference<List<TimelineMessageRecordFfi>>(emptyList())
    protected val muteRead =
        AtomicReference<(String, String) -> ChatNotificationSettingsFfi> { _, _ -> muteSettings(muted = false) }
    protected val senderNameRead = AtomicReference<() -> String?> { "Alice" }
    protected val gateRuns = AtomicInteger()
    protected val productionDelays = notificationCandidateRetryDelaysMillis
    private val productionTimeout = notificationCandidateTimeoutMillis

    /** The chat's mute state as MDK reports it. */
    protected fun muteSettings(muted: Boolean) =
        ChatNotificationSettingsFfi(
            ACCOUNT_REF,
            ACCOUNT_REF,
            GROUP_ID,
            muted,
            null,
            0L,
            ChatNotificationModeFfi.ALL,
        )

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

    /** Delivers the fixture message while its chat cannot be read. */
    protected suspend fun withheldMessage(fixture: NotificationBootstrapTestFixture) {
        chatRead.set { error("unreadable") }
        fixture.emitUpdate(fixture.message(MESSAGE_ID, "text"))
        awaitGateRuns(1)
        assertFalse("an unreadable candidate must not post", cardActive())
    }

    /** Runs [block] on a started fixture whose chat row and timeline this test controls. */
    protected fun withFixture(
        accounts: List<AccountSummaryFfi> = emptyList(),
        keepFirstPostContentDeadline: Boolean = false,
        onTimelineQuery: TimelineReads? = null,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = runBlocking {
        NotificationBootstrapTestFixture(
            context = context,
            accounts = accounts,
            groupIdHex = GROUP_ID,
            messageIdHex = MESSAGE_ID,
            emitStartupNotification = false,
            keepFirstPostContentDeadline = keepFirstPostContentDeadline,
            onChatListRow = { _, _ -> chatRead.get()() },
            onTimelineMessages = { _, _ -> TimelinePageFfi(timeline.get(), false, false) },
            onTimelineQuery = onTimelineQuery,
            onDisplayName = { _, _ -> senderNameRead.get()() },
            onChatNotificationSettings = { accountRef, groupIdHex -> muteRead.get()(accountRef, groupIdHex) },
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
    protected fun NotificationBootstrapTestFixture.retryPending(): Boolean {
        val retries = appState.notificationCandidateGate.retries
        return retries.hasPending
    }

    /** The fixture update as a message [id] saying [text]. */
    protected fun NotificationBootstrapTestFixture.message(
        id: String,
        text: String,
    ) = update.copy(notificationKey = "message:$id", messageIdHex = id, previewText = text)

    /** The texts of the message card, oldest first. */
    protected fun cardMessages(): List<String> =
        manager()
            .activeNotifications
            .firstOrNull { it.tag == cardKey.tag && it.id == cardKey.id }
            ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            ?.messages
            .orEmpty()
            .map { it.text.toString() }

    /** Waits until the gate has decided [count] first posts. */
    protected suspend fun awaitGateRuns(count: Int) = awaitMain("$count gate runs") { gateRuns.get() >= count }

    /** Advances the main looper until [condition] holds, naming [what] when it never does. */
    protected suspend fun awaitMain(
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

    protected companion object {
        const val MANY_RETRIES = 5_000
        const val RETRY_DELAY_MS = 20L
        const val WAIT_MS = 20_000L
    }
}
