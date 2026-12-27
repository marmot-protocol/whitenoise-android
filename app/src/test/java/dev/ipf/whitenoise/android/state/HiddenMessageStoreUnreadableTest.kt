package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * Messages removed with "Delete for me" stay hidden while the encrypted hidden-message store cannot be read, and the
 * real hide list applies on its own once the store opens again (#5909). Every wait observes a reread or a published
 * result, bounded in real time, rather than assuming a background read finished within a fixed interval.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class HiddenMessageStoreUnreadableTest {
    private val store = LockableHiddenMessageStore(keySeed = 59)
    private val groupId = conversationTimelineTestGroup().groupIdHex
    private val visible = hydratedRecord(hexId(1), 10uL, "still here")
    private val hidden = hydratedRecord(hexId(2), 20uL, "deleted for me")

    /** Installs the lockable key and starts from an empty hidden-message store. */
    @Before
    fun installLockableKey() = store.install()

    /** Removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() = store.restore()

    /** A cold, unreadable store withholds the timeline, and the first reread publishes it filtered, with no event. */
    @Test
    fun unreadableStoreNeverPublishesHiddenRowAndRecoversWithoutNewEvent() =
        runBlocking {
            val payload = store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                assertNull(controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                assertTrue(controller.timelineIds().isEmpty())

                store.locked.set(false)
                advanceUntil("the timeline recovers") { visible.messageIdHex in controller.timelineIds() }

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
                val recovered = controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId)
                assertEquals(setOf(hidden.messageIdHex), recovered)
                assertEquals(payload, store.payload())
            }
        }

    /** A store that stays shut through a whole retry round keeps the hidden row out and its payload intact. */
    @Test
    fun permanentlyUnreadableStoreKeepsHiddenRowOutAndPayloadIntact() =
        runBlocking {
            val payload = store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                awaitRereads(HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size)

                assertTrue(hidden.messageIdHex !in controller.timelineIds())
                assertNull(controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                assertEquals(payload, store.payload())
            }
        }

    /** A mounted conversation keeps rereading after the first retry round, so a longer outage still recovers. */
    @Test
    fun mountedConversationRecoversAfterTheFirstRetryBudget() =
        runBlocking {
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                awaitRereads(HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size + 1)
                assertTrue(controller.timelineIds().isEmpty())

                store.locked.set(false)
                advanceUntil("the timeline recovers") { visible.messageIdHex in controller.timelineIds() }

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
            }
        }

    /** Once the retry has stopped, the next read that opens a pending key publishes its list to observers. */
    @Test
    fun successfulReadOfAPendingKeyPublishesTheRecoveredList() =
        runBlocking {
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                val appState = controller.appState
                val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, groupId))
                awaitRereads(HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size)
                assertRetryStopped()
                assertNull(appState.hiddenMessageIdsByAccountGroup[key])

                store.locked.set(false)
                assertEquals(setOf(hidden.messageIdHex), appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
                advanceUntil("the read publishes") { appState.hiddenMessageIdsByAccountGroup[key] != null }

                assertEquals(setOf(hidden.messageIdHex), appState.hiddenMessageIdsByAccountGroup[key]?.value)
            }
        }

    /** An unreadable store admits no new row, but a row already shown still leaves at its disappearing deadline. */
    @Test
    fun unreadableStoreStillDropsShownRowsPastTheirDeadline() =
        runBlocking {
            val now = AtomicLong(LIVE_MILLIS)
            val expiring =
                // A sent message, so its deadline is not deferred until read.
                hydratedRecord(hexId(3), 30uL, "disappearing").copy(
                    direction = "sent",
                    retentionSeconds = RETENTION_SECONDS,
                    retentionExpiresAt = EXPIRES_AT_SECONDS,
                )
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            withClockedController(listOf(visible, hidden, expiring), now::get) { controller ->
                assertEquals(listOf(visible.messageIdHex, expiring.messageIdHex), controller.timelineIds())
                // A fresh ciphertext the decrypted cache has never seen, so the next read must reach the locked key.
                store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
                store.locked.set(true)
                assertNull(controller.appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))

                now.set(EXPIRED_MILLIS)
                controller.publishTimelineFromIndexes()

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
            }
        }

    /** A window that changes no row still notices an unreadable list, starts its recovery and applies the result. */
    @Test
    fun unchangedWindowStillStartsRecoveryOfAnUnreadableList() =
        runBlocking {
            val page = TimelinePageFfi(listOf(visible, hidden), hasMoreBefore = false, hasMoreAfter = false)
            withSeededController(page.messages) { controller ->
                controller.appState.attachConversationController(controller)
                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
                // A fresh ciphertext the decrypted cache has never seen, so the next read must reach the locked key.
                store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
                store.locked.set(true)

                controller.applyTimelinePage(page, replaceWindow = false, updatePagination = true)
                assertTrue(controller.isWithheld)

                store.locked.set(false)
                advanceUntil("the list applies") { controller.timelineIds() == listOf(visible.messageIdHex) }
                assertFalse(controller.isWithheld)
            }
        }

    /** Once the list opens and hides nothing here, a window that changes no row still ends the withholding. */
    @Test
    fun unchangedWindowEndsWithholdingOnceTheListOpens() =
        runBlocking {
            val page = TimelinePageFfi(listOf(visible, hidden), hasMoreBefore = false, hasMoreAfter = false)
            withSeededController(page.messages) { controller ->
                store.seal(ACCOUNT, hexId(9), setOf(hidden.messageIdHex))
                store.locked.set(true)
                controller.applyTimelinePage(page, replaceWindow = false, updatePagination = true)
                assertTrue(controller.isWithheld)

                store.locked.set(false)
                controller.applyTimelinePage(page, replaceWindow = false, updatePagination = true)

                assertFalse(controller.isWithheld)
                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
            }
        }

    /** With nothing stored, a locked Keystore is never consulted, so the chat opens at once. */
    @Test
    fun emptyStoreOpensTimelineWithoutKeystore() =
        runBlocking {
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
            }
        }

    /** A lost key can never open the list again, so the first reread already asks for the person's attention. */
    @Test
    fun lostKeyNeedsAttentionAfterTheFirstReread() =
        runBlocking {
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.keyLost.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                assertTrue(controller.isWithheld)
                assertFalse(controller.asksForAttention())

                awaitRereads(1)
                advanceUntil("the lost key is reported") { controller.asksForAttention() }

                assertTrue("within the first round", store.backgroundKeyReads.get() < RETRY_ROUND)
                assertTrue(controller.timelineIds().isEmpty())
            }
        }

    /** An outage that may still heal stays quiet for a whole retry round, and recovery withdraws the notice. */
    @Test
    fun lockedStoreNeedsAttentionOnlyAfterAWholeRoundAndUntilItOpens() =
        runBlocking {
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                awaitRereads(RETRY_ROUND - 1)
                assertFalse(controller.asksForAttention())

                advanceUntil("the outage is reported") { controller.asksForAttention() }

                store.locked.set(false)
                advanceUntil("the notice leaves") { !controller.asksForAttention() }
                assertFalse(controller.isWithheld)
                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
            }
        }

    /** Clearing a lost list brings back everything it hid, and "Delete for me" works again afterwards. */
    @Test
    fun clearingALostListShowsItsMessagesAndAcceptsNewHides() =
        runBlocking {
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.keyLost.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                val appState = controller.appState
                appState.attachConversationController(controller)
                advanceUntil("the lost key is reported") { controller.asksForAttention() }
                assertFalse(appState.hideMessageForMe(ACCOUNT, groupId, visible.messageIdHex))

                assertTrue(appState.clearUnreadableHiddenMessageStore())

                assertFalse(controller.asksForAttention())
                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
                assertNull(store.payload())
                assertTrue(appState.hideMessageForMe(ACCOUNT, groupId, visible.messageIdHex))
                assertEquals(setOf(visible.messageIdHex), appState.hiddenMessageIdsInGroupOrNull(ACCOUNT, groupId))
            }
        }

    /** A list that opens again before the person confirms is applied, not thrown away. */
    @Test
    fun clearingKeepsAListThatOpensAfterAll() =
        runBlocking {
            val payload = store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.locked.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                assertTrue(controller.isWithheld)

                store.locked.set(false)
                assertTrue(controller.appState.clearUnreadableHiddenMessageStore())

                assertEquals(listOf(visible.messageIdHex), controller.timelineIds())
                assertEquals(payload, store.payload())
            }
        }

    /** Clearing also drops entries from before the store was encrypted, which it would otherwise import again. */
    @Test
    fun clearingDropsHidesThatWereNeverMigrated() =
        runBlocking {
            store.leaveUnmigrated(ACCOUNT, groupId, setOf(visible.messageIdHex))
            store.seal(ACCOUNT, groupId, setOf(hidden.messageIdHex))
            store.keyLost.set(true)
            withSeededController(listOf(visible, hidden)) { controller ->
                controller.appState.attachConversationController(controller)
                assertTrue(controller.isWithheld)

                assertTrue(controller.appState.clearUnreadableHiddenMessageStore())

                assertEquals(listOf(visible.messageIdHex, hidden.messageIdHex), controller.timelineIds())
                assertNull(store.payload())
            }
        }

    /** Whether this conversation would show the unreadable-list notice. */
    private fun ConversationController.asksForAttention() = appState.hiddenMessageStoreNeedsAttention(ACCOUNT, groupId)

    /** The published timeline's message ids in display order. */
    private fun ConversationController.timelineIds(): List<String> = timeline.map { it.record.messageIdHex }

    /** Advances the clock until [count] more scheduled rereads have reached the key than had when it was called. */
    private fun awaitRereads(count: Int) {
        val target = store.backgroundKeyReads.get() + count
        advanceUntil("$count scheduled rereads") { store.backgroundKeyReads.get() >= target }
    }

    /** Checks that a stopped retry makes no further reread across two capped delays. */
    private fun assertRetryStopped() {
        val reads = store.backgroundKeyReads.get()
        repeat(STOPPED_CHECK_STEPS) { step() }
        assertEquals("the retry stopped after its first round", reads, store.backgroundKeyReads.get())
    }

    /**
     * Advances the main looper in short steps until [condition] holds. A background reread lands in real time, so
     * each step also gives it a moment, and the wait is bounded in real time.
     */
    private fun advanceUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + WAIT_MILLIS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            step()
        }
    }

    /** Lets a background read land, then advances the main looper by one step and runs what became due. */
    private fun step() {
        Thread.sleep(POLL_MILLIS)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(STEP_MILLIS))
    }

    /** Runs a check against a loaded controller on [clockMillis] and closes its scripted subscription. */
    private suspend fun withClockedController(
        seed: List<TimelineMessageRecordFfi>,
        clockMillis: () -> Long,
        block: suspend (ConversationController) -> Unit,
    ) {
        val page = TimelinePageFfi(seed, hasMoreBefore = false, hasMoreAfter = false)
        val subscription = ScriptedConversationTimelineSubscription(snapshotPage = page)
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
                clockMillis = clockMillis,
            )
        try {
            shadowOf(Looper.getMainLooper()).idle()
            controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true)
            block(controller)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        const val WAIT_MILLIS = 20_000L
        val RETRY_ROUND = HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size
        const val POLL_MILLIS = 5L
        const val STEP_MILLIS = 500L

        /** Two capped retry delays, in steps. */
        const val STOPPED_CHECK_STEPS = 120
        const val RETENTION_SECONDS = 60uL
        const val EXPIRES_AT_SECONDS = 2_000uL
        const val LIVE_MILLIS = 1_000_000L
        const val EXPIRED_MILLIS = 3_000_000L
    }
}
