package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.MdkAdoptionDeviceAcceptance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Real MLS, relay and native storage behind the Android conversation controller across Join (#4718). The inviter
 * sends one message around the invitation and then nothing else. The invitee keeps the invitation open, joins, and
 * must see that message once, in order, without a second incoming message to bring it in. Two cases keep the
 * relay's history answer back until seconds after Join, one of them across a return to the foreground.
 *
 * Each case records where the message got to, so a failure names the boundary that lost it: the relay, the native
 * store, or the controller's transcript.
 */
@MdkAdoptionDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class InviteFirstMessageNativeDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "invite-first-message-${UUID.randomUUID()}")
    private val runtimes = mutableListOf<Marmot>()
    private val controllers = mutableListOf<ConversationController>()

    /** Closes controllers and runtimes before deleting only this fixture's generated roots. */
    @After
    fun tearDown() =
        runBlocking {
            withContext(Dispatchers.Main.immediate) { controllers.forEach(ConversationController::onCleared) }
            runtimes.forEach { runtime ->
                runCatching { runtime.shutdownAndClose() }.onFailure { Log.w(TAG, "runtime shutdown failed", it) }
            }
            check(deleteRoot()) { "the fixture root must be removed: $root" }
        }

    /** Deletes this fixture's root, retrying while a closing runtime still releases its store files. */
    private suspend fun deleteRoot(): Boolean {
        repeat(DELETE_ATTEMPTS) {
            if (!root.exists() || root.deleteRecursively()) return true
            delay(POLL_MILLIS)
        }
        return !root.exists()
    }

    /** A message sent before the invitee confirms is shown after Join with no further message. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageSentBeforeJoinIsShownWithoutAnotherMessage() {
        firstMessageIsShown(SendTiming.BEFORE_JOIN, reply = false)
    }

    /** A message sent just after the invitee joins is shown with no further message. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageSentRightAfterJoinIsShownWithoutAnotherMessage() {
        firstMessageIsShown(SendTiming.AFTER_JOIN, reply = false)
    }

    /** The invitee's own reply neither replaces nor reorders the message sent before Join. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageSentBeforeJoinIsShownAheadOfTheInviteesReply() {
        firstMessageIsShown(SendTiming.BEFORE_JOIN, reply = true)
    }

    /** The invitee's own reply neither replaces nor reorders the message sent just after Join. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageSentRightAfterJoinIsShownWithTheInviteesReply() {
        firstMessageIsShown(SendTiming.AFTER_JOIN, reply = true)
    }

    /** A message sent while the invitee's runtime was stopped is shown once it returns and joins. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageSentWhileTheInviteeWasOfflineIsShownWithoutAnotherMessage() {
        firstMessageIsShown(SendTiming.WHILE_OFFLINE, reply = false)
    }

    /** A message whose history answer the relay sends seconds after Join is shown with no further message. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageBehindALateHistoryAnswerIsShownWithoutAnotherMessage() {
        firstMessageIsShown(SendTiming.WHILE_OFFLINE, reply = false, catchUp = CatchUp.LATE)
    }

    /** A return to the foreground while that answer is still outstanding does not lose the message. */
    @Test(timeout = CASE_TIMEOUT_MILLIS)
    fun messageBehindALateHistoryAnswerIsShownAcrossAForegroundReturn() {
        firstMessageIsShown(SendTiming.WHILE_OFFLINE, reply = false, catchUp = CatchUp.LATE_ACROSS_FOREGROUND_RETURN)
    }

    /** Runs one invite, one inviter message and Join, then checks the store and the open transcript. */
    private fun firstMessageIsShown(
        timing: SendTiming,
        reply: Boolean,
        catchUp: CatchUp = CatchUp.PROMPT,
    ) = runBlocking {
        MarmotAndroid.initialize(context)
        check(root.mkdirs()) { "the fixture root must be created: $root" }
        LoopbackNostrRelay(advertisedMaxLimit = DEPLOYED_RELAY_LIMIT).use { relay ->
            val inviter = participant("inviter", relay)
            var invitee = participant("invitee", relay)
            if (timing == SendTiming.WHILE_OFFLINE) close(invitee)
            val members = listOf(invitee.account.accountIdHex)
            val group = inviter.native.createGroup(inviter.account.label, "", members, null).requireCreatedGroupId()
            val sentBeforeJoin = if (timing == SendTiming.AFTER_JOIN) null else sendFirstMessage(inviter, group)
            // Armed only once the inviter is done, so the answers kept back are the invitee's.
            val hold = if (catchUp == CatchUp.PROMPT) null else LoopbackNostrRelay.HistoryHold(GROUP_KIND)
            relay.historyHold = hold
            if (timing == SendTiming.WHILE_OFFLINE) invitee = invitee.copy(native = open(invitee.root, relay))
            val invite = awaitPendingInvite(invitee, group)
            val controller = controller(invitee, invite)
            awaitOpened(controller)
            val joined = withContext(Dispatchers.Main.immediate) { controller.acceptInvite(notify = false) }
            assertTrue("Join must succeed", joined)
            val firstSentSecond = sentBeforeJoin ?: sendFirstMessage(inviter, group)
            if (reply) sendLaterReply(invitee, group, firstSentSecond)

            val expected = if (reply) setOf(FIRST, REPLY) else setOf(FIRST)
            if (hold != null) answerLate(hold, catchUp, controller, invitee, group)
            val stored = awaitStored(invitee, group, expected)
            val shown = awaitShown(controller, expected)
            val evidence =
                "timing=$timing reply=$reply catch_up=$catchUp parked_queries=${hold?.parkedQueries} " +
                    "abandoned_queries=${hold?.abandonedQueries} " +
                    "relay_group_events=${relay.recordedEvents(GROUP_KIND).size} " +
                    "stored=$stored shown=$shown window=${controller.timelineSubscription?.javaClass?.simpleName}"
            Log.i(TAG, evidence)
            assertDelivered(expected, stored, shown, evidence)
            if (reply) {
                assertEquals("the earlier message stays first: $evidence", listOf(FIRST, REPLY), shown)
            }
        }
    }

    /** Sends the only inviter message and records the clock second at completion. */
    private suspend fun sendFirstMessage(
        inviter: Participant,
        group: String,
    ): Long {
        inviter.native.sendText(inviter.account.label, group, FIRST)
        return System.currentTimeMillis() / 1000L
    }

    /** Uses a later timestamp so native same-second tie-breaking cannot decide the reply order. */
    private suspend fun sendLaterReply(
        invitee: Participant,
        group: String,
        firstSentSecond: Long,
    ) {
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (System.currentTimeMillis() / 1000L <= firstSentSecond) delay(POLL_MILLIS)
        }
        invitee.native.sendText(invitee.account.label, group, REPLY)
    }

    /** The store holds each expected message once and the open transcript shows exactly what the store holds. */
    private fun assertDelivered(
        expected: Set<String>,
        stored: List<String>,
        shown: List<String>,
        evidence: String,
    ) {
        assertEquals("the native store must hold the fixture messages: $evidence", expected, stored.toSet())
        assertEquals("the native store must hold each message once: $evidence", expected.size, stored.size)
        assertEquals("the open transcript must show what the store holds: $evidence", stored, shown)
    }

    /**
     * Keeps the relay's history answer back until well after Join, optionally across a return to the foreground,
     * and then lets it through. The message must still be out of reach when the answer is released, or the case
     * would not be testing a late answer.
     */
    private suspend fun answerLate(
        hold: LoopbackNostrRelay.HistoryHold,
        catchUp: CatchUp,
        controller: ConversationController,
        invitee: Participant,
        group: String,
    ) {
        withTimeout(INVITE_TIMEOUT_MILLIS) { while (hold.parkedQueries == 0) delay(POLL_MILLIS) }
        delay(LATE_ANSWER_MILLIS)
        val early = storedTexts(invitee, group, setOf(FIRST))
        check(early.isEmpty()) { "the fixture must keep the message behind the late answer, the store held $early" }
        if (catchUp == CatchUp.LATE_ACROSS_FOREGROUND_RETURN) returnToForeground(controller)
        hold.close()
    }

    /** Runs what the conversation screen asks of its controller on each return to the foreground. */
    private suspend fun returnToForeground(controller: ConversationController) {
        withContext(Dispatchers.Main.immediate) {
            controller.retryInviteAcceptanceAuthority()
            controller.refreshGroupConvergenceOnStart()
        }
    }

    /** Returns the chat-list row once [group] appears as an unanswered invitation. */
    private suspend fun awaitPendingInvite(
        invitee: Participant,
        group: String,
    ): ChatListRowFfi =
        withTimeout(INVITE_TIMEOUT_MILLIS) {
            var row = invitee.native.chatListRow(invitee.account.label, group)
            while (row?.pendingConfirmation != true) {
                delay(POLL_MILLIS)
                row = invitee.native.chatListRow(invitee.account.label, group)
            }
            row
        }

    /** Waits for the initial window and the authoritative invite that enables Join. */
    private suspend fun awaitOpened(controller: ConversationController) {
        withTimeout(INVITE_TIMEOUT_MILLIS) {
            while (
                withContext(Dispatchers.Main.immediate) {
                    controller.isLoading || controller.inviteAcceptanceResolutionPending
                }
            ) {
                delay(POLL_MILLIS)
            }
        }
    }

    /** The fixture texts the native store holds, oldest first, once [expected] arrived or the deadline passed. */
    private suspend fun awaitStored(
        invitee: Participant,
        group: String,
        expected: Set<String>,
    ): List<String> {
        var stored = emptyList<String>()
        withTimeoutOrNull(DELIVERY_TIMEOUT_MILLIS) {
            while (true) {
                stored = storedTexts(invitee, group, expected)
                if (stored.toSet() == expected) break
                delay(POLL_MILLIS)
            }
        }
        return stored
    }

    /** Reads the newest native page in its canonical oldest-first order, including messages from the same second. */
    private fun storedTexts(
        invitee: Participant,
        group: String,
        expected: Set<String>,
    ): List<String> =
        invitee.native
            .timelineMessages(
                invitee.account.label,
                TimelineMessageQueryFfi.page(group, null, null, null, null, null, PAGE),
            ).messages
            .map { it.plaintext }
            .filter { it in expected }

    /** The fixture texts on the open transcript, in display order, once [expected] showed or the deadline passed. */
    private suspend fun awaitShown(
        controller: ConversationController,
        expected: Set<String>,
    ): List<String> {
        var shown = emptyList<String>()
        withTimeoutOrNull(DELIVERY_TIMEOUT_MILLIS) {
            while (true) {
                shown =
                    withContext(Dispatchers.Main.immediate) {
                        controller.timeline.map { it.record.plaintext }.filter { it in expected }
                    }
                if (shown.toSet() == expected) break
                delay(POLL_MILLIS)
            }
        }
        return shown
    }

    /** The production controller on the invitee's native runtime, opened on the unanswered invitation. */
    private suspend fun controller(
        invitee: Participant,
        invite: ChatListRowFfi,
    ): ConversationController {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accounts = listOf(invitee.account),
                activeAccountRef = invitee.account.label,
                accountIdHexResolver = { invitee.account.accountIdHex },
                initialMarmotRuntime = AppMarmotRuntime(invitee.root.path, invitee.native),
            )
        val item = chatListItemFromProjection(row = invite, activeAccountIdHex = invitee.account.accountIdHex)
        return withContext(Dispatchers.Main.immediate) {
            ConversationController(
                appState = state,
                initialGroup = item.group,
                initialChatListRow = invite,
                initialInviteConfirmationUnresolved = item.inviteConfirmationUnresolved,
                initialIsDm = item.isDm(),
                startOnConstruction = true,
            )
        }.also { controllers += it }
    }

    /** Creates a generated identity on a loopback-only runtime. */
    private suspend fun participant(
        name: String,
        relay: LoopbackNostrRelay,
    ): Participant {
        val directory = File(root, name)
        val relays = listOf(relay.url)
        val native = open(directory, relay)
        return Participant(directory, native, native.createIdentity(relays, relays))
    }

    /** Opens and starts a loopback-only runtime on [directory]. */
    private suspend fun open(
        directory: File,
        relay: LoopbackNostrRelay,
    ): Marmot {
        val native =
            Marmot.newWithConfiguration(
                directory.path,
                listOf(relay.url),
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    deployment = marmotDeploymentWhiteNoise(),
                ),
            )
        runtimes += native
        native.start()
        return native
    }

    /** Stops [participant]'s runtime, the way a process that is not running misses live delivery. */
    private suspend fun close(participant: Participant) {
        runtimes -= participant.native
        participant.native.shutdownAndClose()
    }

    /** When the inviter sends its only message, relative to the invitee's Join. */
    private enum class SendTiming { BEFORE_JOIN, AFTER_JOIN, WHILE_OFFLINE }

    /** How the relay answers the invitee's history query for the group. */
    private enum class CatchUp { PROMPT, LATE, LATE_ACROSS_FOREGROUND_RETURN }

    /** One generated account with its own native store. */
    private data class Participant(
        val root: File,
        val native: Marmot,
        val account: AccountSummaryFfi,
    )

    private companion object {
        const val TAG = "InviteFirstMessage"
        const val GROUP_KIND = 445
        const val FIRST = "The inviter's first message"
        const val REPLY = "The invitee's reply"
        const val PAGE = 100u
        const val POLL_MILLIS = 100L
        const val DELETE_ATTEMPTS = 50
        const val INVITE_TIMEOUT_MILLIS = 40_000L
        const val DELIVERY_TIMEOUT_MILLIS = 30_000L
        const val LATE_ANSWER_MILLIS = 3_000L
        const val CASE_TIMEOUT_MILLIS = 115_000L

        // Stored history is only replayed from a relay whose query cap MDK knows, as deployed relays advertise.
        const val DEPLOYED_RELAY_LIMIT = 500
    }
}
