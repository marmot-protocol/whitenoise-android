package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.Notification.GROUP_ALERT_CHILDREN
import dev.ipf.marmotkit.NotificationTriggerFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The presenter's first posts through a real alert budget: a catch-up backlog rings once for the whole
 * cohort, a live burst rings once, a rejected write hands its ring back, and every written card reaches
 * the notification manager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNotificationPresenterAlertBudgetTest : LocalNotificationPresenterConversationHarness() {
    private val posted = mutableListOf<Notification>()
    private var rejectNextWrite = false
    private var now = 1_700_000_000_000L
    private var elapsed = 0L
    private val catchUpWindow = NotificationCatchUpWindow(clock = { elapsed })
    private var speaking = false

    /** Grants the permission, pins the clock and records every write instead of consulting the shade. */
    @Before
    override fun setUp() {
        super.setUp()
        posted.clear()
        rejectNextWrite = false
        speaking = false
        presenter =
            LocalNotificationPresenter(
                context = context,
                postPacer = unpacedPostPacer(),
                groupReconciliation = {},
                nowMillis = { now },
                alertBudget = NotificationAlertBudget(catchUpWindow),
                spokenAudioPlaying = { speaking },
                notificationPoster = { notificationManager, tag, id, notification ->
                    if (rejectNextWrite) {
                        rejectNextWrite = false
                        throw IllegalStateException("shade rejected the write")
                    }
                    posted += notification
                    notificationManager.notify(tag, id, notification)
                },
            )
    }

    /** Coming back online writes every backlog card, rings once, and a live card soon after rings again. */
    @Test
    fun reconnectBacklogRingsOnce() =
        runBlocking {
            catchUpWindow.open()
            repeat(3) { index ->
                now += 20_000
                assertTrue(showBudgetCard("old-$index", timestampMs = now - 600_000, isMention = index == 2))
            }
            catchUpWindow.close()
            elapsed += NOTIFICATION_CATCH_UP_TAIL_MS + 1
            // Inside what would be the burst window of the cohort's ring: it must still ring.
            now += 6_000
            assertTrue(showBudgetCard("live"))

            assertEquals(4, posted.size)
            assertEquals(
                "one ring for the cohort, then the live message rings again",
                listOf(false, true, true, false),
                posted.map { it.isOnlyAlertOnce() },
            )
        }

    /** A live burst rings for its first card; the followers join it silently; the next burst rings again. */
    @Test
    fun liveBurstRingsOnce() =
        runBlocking {
            assertTrue(showBudgetCard("first"))
            now += 1_000
            assertTrue(showBudgetCard("second"))
            now += 1_000
            assertTrue(showBudgetCard("third"))
            now += NOTIFICATION_ALERT_BURST_WINDOW_MS
            assertTrue(showBudgetCard("later"))

            assertEquals(listOf(false, true, true, false), posted.map { it.isOnlyAlertOnce() })
        }

    /** A fresh mention rings even inside a burst. */
    @Test
    fun freshMentionRingsInsideABurst() =
        runBlocking {
            assertTrue(showBudgetCard("first"))
            now += 1_000
            assertTrue(showBudgetCard("mention", isMention = true))
            assertFalse(posted.last().isOnlyAlertOnce())
        }

    /** A card the shade rejects hands its ring back, so the next card rings instead of joining a phantom burst. */
    @Test
    fun aRejectedWriteHandsTheRingBack() =
        runBlocking {
            rejectNextWrite = true
            assertFalse(showBudgetCard("lost"))
            now += 1_000
            assertTrue(showBudgetCard("next"))

            assertEquals(1, posted.size)
            assertFalse(posted.single().isOnlyAlertOnce())
        }

    /**
     * Agent completions starts with no sound and no vibration. Its card hands the ring back but is written as a
     * normal post, so it keeps its heads-up banner, and a person's message a second later still rings.
     */
    @Test
    fun aSilentAgentCompletionLeavesTheNextMessageAudible() =
        runBlocking {
            AgentCompletionRegistry.remember("account-a", "group-a", "done")
            try {
                assertTrue(showBudgetCard("done"))
                now += 1_000
                assertTrue(showBudgetCard("person"))
            } finally {
                AgentCompletionRegistry.clearForTest()
            }

            val completion = posted.first()
            assertEquals(NotificationChannelSpec.AGENT_COMPLETIONS.id, completion.channelId)
            assertEquals("the soundless card is not built silent", GROUP_ALERT_CHILDREN, completion.groupAlertBehavior)
            assertFalse("the next message rings", posted.last().isOnlyAlertOnce())
        }

    /** Over speech a message card is written silently and a mention rings; once speech stops, cards ring. */
    @Test
    fun spokenAudioWritesMessagesSilentlyButMentionsRing() =
        runBlocking {
            speaking = true
            assertTrue(showBudgetCard("during"))
            now += NOTIFICATION_ALERT_BURST_WINDOW_MS
            assertTrue(showBudgetCard("mention", isMention = true))
            speaking = false
            now += NOTIFICATION_ALERT_BURST_WINDOW_MS
            assertTrue(showBudgetCard("after"))

            assertEquals(3, posted.size)
            assertEquals(listOf(true, false, false), posted.map { it.isOnlyAlertOnce() })
        }

    /** Speech quiets messages only, so an invite that arrives over a podcast still rings. */
    @Test
    fun spokenAudioLeavesAnInviteAudible() =
        runBlocking {
            speaking = true
            val invite =
                alertBudgetUpdate(messageIdHex = "invite", timestampMs = now)
                    .copy(trigger = NotificationTriggerFfi.GROUP_INVITE)
            assertTrue(presenter.show(invite, shortNpub = { it }))

            assertEquals(listOf(false), posted.map { it.isOnlyAlertOnce() })
        }

    /** Shows a first post for [messageIdHex] in the default test chat. */
    private suspend fun showBudgetCard(
        messageIdHex: String,
        timestampMs: Long = now,
        isMention: Boolean = false,
    ): Boolean =
        presenter.show(
            alertBudgetUpdate(messageIdHex = messageIdHex, timestampMs = timestampMs, isMention = isMention),
            shortNpub = { it },
        )
}
