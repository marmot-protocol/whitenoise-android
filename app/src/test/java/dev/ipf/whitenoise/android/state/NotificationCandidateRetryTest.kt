package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Notification
import android.hardware.biometrics.BiometricManager
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.testProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** A first post whose state cannot be read is withheld until a later read decides it, and is not lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationCandidateRetryTest : NotificationCandidateRetryTestBase() {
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

    /** Opening the app and leaving it again without opening the chat keeps the retry. */
    @Test
    fun openingAndLeavingTheAppKeepsTheRetry() =
        assertRetrySurvives { state ->
            state.setAppInForeground(true)
            state.setAppInForeground(false)
        }

    /** Leaving the app while a message waits keeps the retry. */
    @Test
    fun leavingTheAppKeepsTheRetry() =
        withFixture { fixture ->
            fixture.onMain { fixture.appState.setAppInForeground(true) }
            withheldMessage(fixture)
            fixture.onMain { fixture.appState.setAppInForeground(false) }
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** Opening another chat, and the same chat under another account, keeps the retry. */
    @Test
    fun openingAnotherChatKeepsTheRetry() =
        assertRetrySurvives { state ->
            state.setAppInForeground(true)
            state.setActiveConversationFromUi(ACCOUNT_REF, OTHER_GROUP_ID)
            state.setActiveConversationFromUi("account-b", GROUP_ID)
        }

    /** A sweep that prunes older disappearing messages of the chat keeps the retry. */
    @Test
    fun aSweepOfOlderMessagesKeepsTheRetry() =
        withFixture { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            withheldMessage(fixture)
            sweep(fixture)
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** A waiting reaction still posts after a sweep pruned messages, without the text it quoted before the sweep. */
    @Test
    fun aSweepDropsTheQuoteOfAWaitingReaction() =
        withFixture { fixture ->
            chatRead.set { error("unreadable") }
            val message = fixture.message(MESSAGE_ID, "text")
            fixture.emitUpdate(message.copy(reactionEmoji = "👍", reactedToPreview = QUOTED_TEXT))
            awaitGateRuns(1)
            assertTrue("the reaction must wait", fixture.retryPending())
            sweep(fixture)
            chatRead.set { null }
            awaitMain("the reaction") { reactionCard() != null }
            awaitMain("the retry to end") { !fixture.retryPending() }
            pumpFor(NO_POST_WINDOW_MS)
            val card = requireNotNull(reactionCard()).extras.toString()
            assertTrue("the reaction itself must show", card.contains("👍"))
            assertFalse("a pruned message must not be quoted", card.contains(QUOTED_TEXT))
        }

    /** A waiting message that was read on a linked device and then pruned by a sweep is not shown any more. */
    @Test
    fun aSweepThatPrunedTheWaitingMessageEndsTheRetry() =
        withFixture { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            withheldMessage(fixture)
            timeline.set(listOf(record(NEWER_ID, 13uL)))
            sweep(fixture)
            chatRead.set { readRow(marker = NEWER_ID) }
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("a pruned message must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** A sweep while a waiting message's card is being written turns that card down, and the message still posts. */
    @Test
    fun aSweepDuringTheWriteKeepsAWaitingMessage() =
        withFixture { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            withheldMessage(fixture)
            val swept = sweepDuringTheFirstWrite(fixture)
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
            assertTrue("the sweep must have met the first write", swept.get())
        }

    /** The same holds for a message whose state was readable when it arrived. */
    @Test
    fun aSweepDuringTheWriteKeepsANewMessage() =
        withFixture { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            val swept = sweepDuringTheFirstWrite(fixture)
            fixture.emitUpdate(fixture.message(MESSAGE_ID, "text"))
            awaitMain("the message") { cardMessages() == listOf("text") }
            assertTrue("the sweep must have met the first write", swept.get())
        }

    /** Opening its own chat ends the retry, even when the chat is left again before the state can be read. */
    @Test
    fun openingItsOwnChatEndsTheRetry() =
        assertRetryEnds { fixture ->
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                fixture.appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
                fixture.appState.clearActiveConversation()
                fixture.appState.setAppInForeground(false)
            }
        }

    /** A chat opened while the retry was reading its state ends that retry before it posts. */
    @Test
    fun openingItsOwnChatDuringARetryReadEndsTheRetry() =
        withFixture { fixture ->
            withheldMessage(fixture)
            duringARead {
                fixture.onMain {
                    fixture.appState.setAppInForeground(true)
                    fixture.appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
                    fixture.appState.clearActiveConversation()
                    fixture.appState.setAppInForeground(false)
                }
            }
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("an opened chat must not alert", pumpFor(NO_POST_WINDOW_MS))
        }

    /** Leaving the app while the retry was reading its state posts on the following retry. */
    @Test
    fun leavingTheAppDuringARetryReadKeepsTheRetry() =
        withFixture { fixture ->
            fixture.onMain { fixture.appState.setAppInForeground(true) }
            withheldMessage(fixture)
            duringARead { fixture.onMain { fixture.appState.setAppInForeground(false) } }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** A readable first post that spans leaving the app is refused at its write, then posts. */
    @Test
    fun aFirstPostSpanningLeavingTheAppPosts() =
        withFixture { fixture ->
            fixture.onMain { fixture.appState.setAppInForeground(true) }
            duringARead(start = { fixture.emitUpdate(fixture.message(MESSAGE_ID, "text")) }) {
                fixture.onMain { fixture.appState.setAppInForeground(false) }
            }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** A readable first post whose chat is opened while it is read stays refused. */
    @Test
    fun aFirstPostWhoseChatIsOpenedStaysSilent() =
        withFixture { fixture ->
            duringARead(start = { fixture.emitUpdate(fixture.message(MESSAGE_ID, "text")) }) {
                fixture.onMain {
                    fixture.appState.setAppInForeground(true)
                    fixture.appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
                    fixture.appState.clearActiveConversation()
                    fixture.appState.setAppInForeground(false)
                }
            }
            awaitGateRuns(1)
            assertFalse("an opened chat must not alert", pumpFor(NO_POST_WINDOW_MS))
            assertFalse("nothing is left to retry", fixture.retryPending())
        }

    /** A message read again while the lock screen is in front is announced without its text, not held back. */
    @Test
    fun theLockScreenDoesNotHoldTheRetry() =
        withFixture { fixture ->
            withheldMessage(fixture)
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                showAppLock(fixture.appState)
            }
            chatRead.set { null }
            awaitMain("the message") { fixture.activeCardNotificationOrNull() != null }
            val card = checkNotNull(fixture.activeCardNotificationOrNull())
            assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
            assertFalse("the text stays behind the lock", "text" in cardMessages())
        }

    /** Muting the chat ends the retry behind the lock screen too. */
    @Test
    fun mutingTheChatEndsTheRetryBehindTheLockScreen() =
        withFixture { fixture ->
            withheldMessage(fixture)
            muteRead.set { _, _ -> muteSettings(muted = true) }
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                showAppLock(fixture.appState)
            }
            awaitMain("the retry to end") { !fixture.retryPending() }
            assertFalse("a muted chat stays silent", cardActive())
        }

    /** #6351: leaving the lock screen without unlocking keeps the retry, which then posts the message in full. */
    @Test
    fun leavingTheLockScreenKeepsTheRetry() =
        withFixture { fixture ->
            withheldMessage(fixture)
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                showAppLock(fixture.appState)
                fixture.appState.setAppInForeground(false)
            }
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
            assertTrue("the app is still locked", fixture.appState.appLock.screenVisible)
        }

    /** Muting the chat while its message waits ends the retry. */
    @Test
    fun mutingTheChatEndsTheRetry() = assertRetryEnds { muteRead.set { _, _ -> muteSettings(muted = true) } }

    /** A mute state that cannot be read is not taken as "not muted": the retry waits until it can be. */
    @Test
    fun anUnreadableMuteStateKeepsWaiting() =
        withFixture { fixture ->
            withheldMessage(fixture)
            muteRead.set { _, _ -> error("unreadable") }
            chatRead.set { null }
            assertFalse("nothing is posted while the mute state is unknown", pumpFor(NO_POST_WINDOW_MS))
            muteRead.set { _, _ -> muteSettings(muted = false) }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** A message deleted while it waits never alerts. */
    @Test
    fun deletingTheMessageEndsTheRetry() =
        assertRetryEnds { fixture ->
            fixture.awaitRuntimeEventSubscription()
            fixture.emitRuntimeEvent(deletion(MESSAGE_ID))
            val removals = fixture.appState.notificationContentInvalidations
            awaitMain("the deletion") { removals.isRemoved(ACCOUNT_REF, GROUP_ID, MESSAGE_ID) }
        }

    /** An edit made while its message waits keeps the one alert, with the text it arrived with like any card. */
    @Test
    fun anEditedMessageStillPostsOnce() =
        withFixture { fixture ->
            withheldMessage(fixture)
            timeline.set(listOf(record(MESSAGE_ID, 12uL).copy(plaintext = "corrected")))
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
            awaitMain("the retry to end") { !fixture.retryPending() }
            pumpFor(NO_POST_WINDOW_MS)
            assertEquals(listOf("text"), cardMessages())
        }

    /** The caches cleared by an account switch end the retry. */
    @Test
    fun switchingTheAccountEndsTheRetry() =
        assertRetryEnds { fixture ->
            fixture.onMain { fixture.appState.clearCrossAccountCachesForTest() }
        }

    /** Wiping an account that is not the active one ends its retry. */
    @Test
    fun wipingAnInactiveAccountEndsTheRetry() =
        assertRetryEnds(accounts = twoAccounts()) { fixture ->
            removeAccount(fixture)
        }

    /** A removed account ends the retry although its mute state cannot be read any more. */
    @Test
    fun wipingAnAccountEndsTheRetryWhileItsMuteStateIsUnreadable() =
        assertRetryEnds(accounts = twoAccounts()) { fixture ->
            muteRead.set { _, _ -> error("the account is gone") }
            removeAccount(fixture)
        }

    /** Opening its own chat ends the retry although the chat's mute state cannot be read. */
    @Test
    fun openingItsOwnChatEndsTheRetryWhileTheMuteStateIsUnreadable() =
        assertRetryEnds { fixture ->
            muteRead.set { _, _ -> error("unreadable") }
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                fixture.appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
                fixture.appState.clearActiveConversation()
                fixture.appState.setAppInForeground(false)
            }
        }

    /** Two messages of one chat that waited through a visibility change share its card, each shown once. */
    @Test
    fun twoWaitingMessagesOfOneChatBothPost() =
        withFixture { fixture ->
            chatRead.set { error("unreadable") }
            fixture.emitUpdate(fixture.message(MESSAGE_ID, "first"))
            fixture.emitUpdate(fixture.message(NEWER_ID, "second"))
            awaitGateRuns(2)
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                fixture.appState.setAppInForeground(false)
            }
            chatRead.set { null }
            awaitMain("both messages") { cardMessages().sorted() == listOf("first", "second") }
            awaitMain("the retries to end") { !fixture.retryPending() }
            pumpFor(NO_POST_WINDOW_MS)
            assertEquals(listOf("first", "second"), cardMessages().sorted())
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

    /** Taking the app's permission to notify ends the retry, and giving it back does not bring the alert back. */
    @Test
    fun turningNotificationsOffEndsTheRetry() =
        assertRetryEnds {
            val app = Shadows.shadowOf(RuntimeEnvironment.getApplication())
            app.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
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

    /** Withholds a message, applies [change], and expects it to post once its state can be read. */
    private fun assertRetrySurvives(change: (WhiteNoiseAppState) -> Unit) =
        withFixture { fixture ->
            withheldMessage(fixture)
            fixture.onMain { change(fixture.appState) }
            chatRead.set { null }
            awaitMain("the message") { cardMessages() == listOf("text") }
        }

    /** Withholds a message, applies [change], and expects its retry to end without a card. */
    private fun assertRetryEnds(
        accounts: List<AccountSummaryFfi> = emptyList(),
        change: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = withFixture(accounts) { fixture ->
        withheldMessage(fixture)
        change(fixture)
        chatRead.set { null }
        awaitMain("the retry to end") { !fixture.retryPending() }
        assertFalse("the ended retry must not alert", pumpFor(NO_POST_WINDOW_MS))
    }

    /** Runs [change] while a read of the chat, begun by [start] or by a retry, is held open, then lets it succeed. */
    private suspend fun duringARead(
        start: () -> Unit = {},
        change: suspend () -> Unit,
    ) {
        notificationCandidateTimeoutMillis = WAIT_MS
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        chatRead.set {
            reading.countDown()
            release.await()
            null
        }
        try {
            start()
            awaitMain("the read to begin") { reading.count == 0L }
            change()
        } finally {
            chatRead.set { null }
            release.countDown()
        }
    }

    /** Turns App Lock on, which shows its screen over the open app. */
    private fun showAppLock(state: WhiteNoiseAppState) {
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        state.appLock.updateRequired(true)
        assertTrue(state.appLock.screenVisible)
    }

    /** Takes the messages' own account off the device, as wiping it does. */
    private suspend fun removeAccount(fixture: NotificationBootstrapTestFixture) =
        fixture.onMain {
            val remaining = fixture.appState.accounts.filterNot { it.label == ACCOUNT_REF }
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setAccounts", List::class.java)
                .apply { isAccessible = true }
                .invoke(fixture.appState, remaining)
        }

    /** Applies a sweep that pruned an expired message of the chat. */
    private suspend fun sweep(fixture: NotificationBootstrapTestFixture) {
        fixture.appState.applyRetentionSweepOutcomes(ACCOUNT_REF, listOf(prunedOutcome()), null)
    }

    /** Runs [sweep] once, after the first card has registered and before it is written. Returns whether it has run. */
    private fun sweepDuringTheFirstWrite(fixture: NotificationBootstrapTestFixture): AtomicBoolean {
        val swept = AtomicBoolean(false)
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    val registered =
                        op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_REGISTER
                    if (registered && swept.compareAndSet(false, true)) runBlocking { sweep(fixture) }
                }
            }
        return swept
    }

    /** The chat's reaction card, or null while there is none. */
    private fun reactionCard(): Notification? {
        val key = LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)
        return manager().activeNotifications.firstOrNull { it.tag == key.tag && it.id == key.id }?.notification
    }

    /** MDK's report that it pruned one expired message of the chat. */
    private fun prunedOutcome() =
        RetentionSweepGroupOutcomeFfi(
            groupIdHex = GROUP_ID,
            status = RetentionSweepStatusFfi.PRUNED,
            prunedMessages = 1uL,
            secretsDeleted = 0uL,
            mediaCiphertextSha256 = emptyList(),
            failureKind = null,
        )

    /** Another account in front, and the messages' own account behind it. */
    private fun twoAccounts() =
        listOf(
            AccountSummaryFfi("account-b", "22".repeat(32), true, false, false, true, false),
            AccountSummaryFfi(ACCOUNT_REF, "11".repeat(32), true, false, false, true, false),
        )

    private companion object {
        const val OTHER_GROUP_ID = "cd34ab12"
        const val MOST_WAITING = 64
        const val QUOTED_TEXT = "meet at noon"
        const val STUCK_READ_BUDGET_MS = 100L
    }
}
