package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** An unread message alerts without its content while the "Delete for me" list cannot be read, and never as hidden. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
internal class NotificationUnreadableHideListTest : NotificationCandidateRetryTestBase() {
    private val store = LockableHiddenMessageStore(keySeed = 73)

    /** Shuts a "Delete for me" list that holds an older message. */
    @Before
    fun shutTheList() {
        store.install()
        store.seal(ACCOUNT_REF, GROUP_ID, setOf(OLDER_ID))
        store.locked.set(true)
    }

    /** Restores the shared test keys. */
    @After
    fun openTheStore() = store.restore()

    /** A shut list costs the content, not the alert: one card without sender or text, even if the list opens later. */
    @Test
    fun anUnreadableHideListPostsAGenericAlert() =
        withFixture { fixture ->
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitMain("the generic alert") { cardActive() }
            awaitMain("the retry to end") { !fixture.retryPending() }
            store.locked.set(false)
            pumpFor(NO_POST_WINDOW_MS)
            assertGenericCard(fixture)
        }

    /** With the production waits, a list the Keystore keeps shut still alerts and ends the drain within a push wake. */
    @Test
    fun theGenericAlertFitsInsideAPushWake() =
        withFixture { fixture ->
            notificationCandidateRetryDelaysMillis = productionDelays
            val drained = fixture.appState.notificationDrainSequence
            val before = drained.get()
            val startedAt = SystemClock.uptimeMillis()
            emitWithheld(fixture)
            awaitMain("the generic alert") { cardActive() }
            awaitMain("the drain to end") { drained.get() > before }
            val waited = SystemClock.uptimeMillis() - startedAt
            assertTrue("the alert took $waited ms, longer than a push wake", waited < PUSH_WAKE_MS)
            assertGenericCard(fixture)
        }

    /** A message deleted after its generic alert takes that card with it. */
    @Test
    fun deletingTheMessageRemovesItsGenericAlert() =
        withFixture { fixture ->
            fixture.awaitRuntimeEventSubscription()
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitMain("the generic alert") { cardActive() }
            fixture.emitRuntimeEvent(deletion(MESSAGE_ID))
            awaitMain("the card to leave") { !cardActive() }
        }

    /** A list that opens while the message waits leaves the ordinary alert. */
    @Test
    fun aListThatOpensMeanwhileLeavesTheOrdinaryAlert() =
        withFixture { fixture ->
            emitWithheld(fixture)
            store.locked.set(false)
            awaitMain("the message") { cardMessages() == listOf(SECRET_TEXT) }
        }

    /** A list that opens and holds the message withholds it. */
    @Test
    fun aHiddenMessageStaysSilentOnceTheListOpens() {
        store.locked.set(false)
        store.seal(ACCOUNT_REF, GROUP_ID, setOf(MESSAGE_ID))
        store.locked.set(true)
        assertStaysSilent { store.locked.set(false) }
    }

    /** With every retry place taken the generic alert is posted at once. */
    @Test
    fun theGenericAlertIsPostedWhenNoRetryPlaceIsFree() =
        withFixture { fixture ->
            val retries = fixture.appState.notificationCandidateGate.retries
            fixture.onMain { while (retries.tryAcquire()) Unit }
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitMain("the generic alert") { cardActive() }
            assertGenericCard(fixture)
        }

    /** A list known not to come back on its own is not waited for. */
    @Test
    fun theGenericAlertDoesNotWaitForAListKnownToBeLost() =
        withFixture { fixture ->
            notificationCandidateRetryDelaysMillis = listOf(LONGER_THAN_THE_TEST_MS)
            fixture.onMain {
                val recovery = fixture.appState.hiddenMessageStoreRecovery()
                recovery.needsAttention.value = true
            }
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitMain("the generic alert") { cardActive() }
            assertGenericCard(fixture)
        }

    /** A list that shuts right after an ordinary alert leaves that card its late sender name. */
    @Test
    fun aListThatShutsAfterTheAlertKeepsTheLateSenderName() {
        store.locked.set(false)
        val posted = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            afterTheFirstWrite {
                store.seal(ACCOUNT_REF, GROUP_ID, setOf(OLDER_ID))
                store.locked.set(true)
                posted.countDown()
            }
        withFixture(keepFirstPostContentDeadline = true) { fixture ->
            senderNameRead.set {
                posted.await(WAIT_MS, TimeUnit.MILLISECONDS)
                LATE_NAME
            }
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitMain("the alert") { cardMessages() == listOf(SECRET_TEXT) }
            awaitMain("the list to shut after the alert") { store.locked.get() }
            awaitMain("the late sender name") { activeCardText().orEmpty().contains(LATE_NAME) }
        }
    }

    /** A message already read stays silent while the list is shut. */
    @Test
    fun aReadMessageStaysSilent() {
        timeline.set(listOf(record(MESSAGE_ID, 12uL)))
        chatRead.set { readRow(marker = MESSAGE_ID) }
        assertStaysSilent()
    }

    /** A message its sender deleted stays silent while the list is shut. */
    @Test
    fun aDeletedMessageStaysSilent() {
        timeline.set(listOf(record(MESSAGE_ID, 12uL, deleted = true)))
        assertStaysSilent()
    }

    /** A message in a group this account has not accepted stays silent while the list is shut. */
    @Test
    fun aMessageBehindAnUnacceptedInviteStaysSilent() {
        chatRead.set { readRow(marker = OLDER_ID, unread = 1uL).copy(pendingConfirmation = true) }
        assertStaysSilent()
    }

    /** A chat whose own state cannot be read either gets no generic alert. */
    @Test
    fun anUnreadableChatStaysSilent() {
        chatRead.set { error("unreadable") }
        assertStaysSilent()
    }

    /** A failed agent run, which alerts even when read, is not announced behind a shut list. */
    @Test
    fun aFailedAgentRunStaysSilent() {
        val turn =
            AgentItemFfi(
                version = 2uL,
                state = AgentItemStateFfi.FAILED,
                title = "run",
                harness = "agent",
                itemId = "turn-1",
                seq = 1uL,
                itemType = "turn",
                fieldsJson = "{}",
                session = null,
                turn = "turn-1",
                startedByMessageIdHex = null,
                settles = emptyList(),
                alerts = true,
            )
        timeline.set(listOf(record(MESSAGE_ID, 12uL).copy(agentItem = turn)))
        assertStaysSilent()
    }

    /** Opening the chat ends the wait, so its message does not alert afterwards. */
    @Test
    fun openingTheChatEndsTheWait() =
        assertWaitEnds { fixture ->
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                fixture.appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
                fixture.appState.clearActiveConversation()
                fixture.appState.setAppInForeground(false)
            }
        }

    /** Muting the chat ends the wait. */
    @Test
    fun mutingTheChatEndsTheWait() = assertWaitEnds { muteRead.set { _, _ -> muteSettings(muted = true) } }

    /** An account switch ends the wait. */
    @Test
    fun switchingTheAccountEndsTheWait() =
        assertWaitEnds { fixture ->
            fixture.onMain { fixture.appState.clearCrossAccountCachesForTest() }
        }

    /** Two messages of one chat share one generic card, which names neither. */
    @Test
    fun twoMessagesOfOneChatShareAGenericCard() =
        withFixture { fixture ->
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            fixture.emitUpdate(fixture.message(NEWER_ID, SECRET_TEXT))
            awaitGateRuns(2)
            awaitMain("the retries to end") { !fixture.retryPending() && cardActive() }
            assertGenericCard(fixture)
        }

    /** Delivers the message and expects it to wait for the list. */
    private suspend fun emitWithheld(fixture: NotificationBootstrapTestFixture) {
        fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
        awaitGateRuns(1)
        assertTrue("the message must wait for the list", fixture.retryPending())
        assertFalse("nothing is posted before the list is read again", cardActive())
    }

    /** Delivers the message, applies [change], lets every retry run and expects no card. */
    private fun assertStaysSilent(change: () -> Unit = {}) =
        withFixture { fixture ->
            notificationCandidateRetryDelaysMillis = listOf(RETRY_DELAY_MS, RETRY_DELAY_MS)
            fixture.emitUpdate(fixture.message(MESSAGE_ID, SECRET_TEXT))
            awaitGateRuns(1)
            change()
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("the message must stay silent", pumpFor(NO_POST_WINDOW_MS))
        }

    /** Runs [change] once, under the first card's write and so before its late content is looked up. */
    private fun afterTheFirstWrite(change: () -> Unit) =
        object : ConversationCardTestHook {
            private val written = AtomicBoolean(false)

            override fun onBarrier(
                op: ConversationCardOp,
                barrier: ConversationCardBarrier,
                notificationTag: String,
                notificationId: Int,
            ) {
                val firstWrite =
                    op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE
                if (firstWrite && written.compareAndSet(false, true)) change()
            }
        }

    /** Holds the message back, applies [change] and expects the wait to end without a card. */
    private fun assertWaitEnds(change: suspend (NotificationBootstrapTestFixture) -> Unit) =
        withFixture { fixture ->
            emitWithheld(fixture)
            change(fixture)
            awaitMain("the wait to end") { !fixture.retryPending() }
            assertFalse("the ended wait must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** One card for the chat that says only that something arrived. */
    private fun assertGenericCard(fixture: NotificationBootstrapTestFixture) {
        val text = activeCardText()
        assertNotNull("the chat's card must be shown", text)
        assertFalse("the text must stay out", text.orEmpty().contains(SECRET_TEXT))
        val update = fixture.update
        val sender = update.sender.displayName.orEmpty()
        assertTrue("the fixture sender must have a name", sender.isNotBlank())
        assertFalse("the sender must stay out", text.orEmpty().contains(sender))
        val chat = update.groupName.orEmpty()
        assertTrue("the fixture chat must have a name", chat.isNotBlank())
        assertFalse("the chat name must stay out", text.orEmpty().contains(chat))
        assertTrue(text.orEmpty().contains(context.getString(R.string.notification_hidden_content)))
        assertEquals("one card for the chat", 1, manager().activeNotifications.count { it.tag == cardKey.tag })
    }

    private companion object {
        const val SECRET_TEXT = "meet at noon"
        const val LATE_NAME = "Late Sender Name"

        /** A wait that no test outlasts, so an alert that posts did not go through it. */
        const val LONGER_THAN_THE_TEST_MS = 10 * WAIT_MS

        /** How long a push wake waits for its alerts before the process may be frozen. */
        const val PUSH_WAKE_MS = 10_000L
    }
}
