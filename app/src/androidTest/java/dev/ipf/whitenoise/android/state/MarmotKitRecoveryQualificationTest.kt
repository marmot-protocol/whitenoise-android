package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.LoopbackBlossomServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Device qualification for the MarmotKit snapshot adopted in #3289, against the real generated runtime and an
 * in-process relay that behaves like the deployed ones: it clamps every query to 500 events, refuses NIP-77 history
 * comparison, and can land a commit long after it was created. Each case checks recovered messages, never only an
 * API's return value. Every identity is generated and every root is deleted afterwards.
 *
 * Both gap cases must wait out MDK's five-minute Welcome allowance. This class runs
 * only on request — see "Recovery qualification" in docs/updating-marmotkit.md.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class MarmotKitRecoveryQualificationTest {
    private lateinit var context: Context
    private lateinit var relay: LoopbackNostrRelay
    private lateinit var blossom: LoopbackBlossomServer
    private lateinit var relays: List<String>
    private var auditEnabled: Boolean? = null
    private val roots = mutableListOf<File>()
    private val runtimes = mutableListOf<Marmot>()

    /** Starts a relay with the deployed limits, and the media server that carries large invites, for each case. */
    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        MarmotAndroid.initialize(context)
        relay =
            LoopbackNostrRelay().apply {
                requestLimitClamp = RELAY_CLAMP
                refuseComparison = arguments.getString("comparison") != "ignore"
            }
        relays = listOf(relay.url)
        blossom = LoopbackBlossomServer()
        if (context.packageName.endsWith(".mdkqualification")) {
            auditEnabled =
                when (arguments.getString("qualificationAuditChoice")) {
                    "enabled" -> true
                    "declined" -> false
                    else -> error("Specify the recovery fixture audit choice")
                }
        }
    }

    /** Closes every runtime this case opened, then the servers, then deletes the generated roots. */
    @After
    fun tearDown() {
        runBlocking { runtimes.forEach { runCatching { it.shutdownAndClose() } } }
        relay.close()
        blossom.close()
        roots.forEach(File::deleteRecursively)
    }

    /**
     * A receiver whose runtime is closed while more events accumulate than the relay returns for one query recovers
     * every message once it reopens, because MDK pages backwards past the clamp (MDK #2274). Six senders send 100
     * messages each, so each sender stays within MLS's 100-message reorder tolerance.
     */
    @Test
    fun offlineReplayBeyondTheRelayClampRecoversEveryMessage() =
        runBlocking<Unit> {
            assertReplayed(replay = sixSendersOffline(), offlineMillis = argument("offlineMillis")?.toLong() ?: 0L)
        }

    /**
     * Replay after more than two minutes offline must page past the relay clamp even without history comparison
     * (MDK #2381, fixed by #2513). Every plaintext is required; a successful catch-up call alone proves nothing.
     */
    @Test
    fun offlineReplayAfterTheLookbackRecoversEveryMessage() =
        runBlocking<Unit> {
            assertReplayed(replay = sixSendersOffline(), offlineMillis = LONG_OFFLINE_MILLIS)
        }

    /** Closes the receiver, then has six senders send 100 messages each, returning the group and what was sent. */
    private suspend fun sixSendersOffline(): Pair<EstablishedGroup, List<String>> {
        val group = establishedGroup(extraSenders = REPLAY_SENDERS - 1)
        close(group.receiver)
        val perSender = argument("replayMessagesPerSender")?.toInt() ?: REPLAY_MESSAGES_PER_SENDER
        val sent =
            group.senders.flatMapIndexed { index, (account, runtime) ->
                (1..perSender).map { "replay-$index-%03d".format(it) }.onEach {
                    runtime.sendText(account.label, group.id, it)
                }
            }
        return group to sent
    }

    /**
     * One sender's 600 messages must all decrypt despite newest-first relay pages and MLS's 100-message reorder
     * tolerance (MDK #2375, fixed by #2513). Ordering and recovery remain entirely inside the native runtime.
     */
    @Test
    fun oneSenderBeyondTheReorderToleranceRecoversEveryMessage() =
        runBlocking<Unit> {
            val group = establishedGroup()
            close(group.receiver)
            val count = argument("replayMessages")?.toInt() ?: SINGLE_SENDER_MESSAGES
            val sent = (1..count).map { "replay-%04d".format(it) }
            sent.forEach { group.sender.runtime.sendText(group.sender.account.label, group.id, it) }
            assertReplayed(group to sent)
        }

    /**
     * After [offlineMillis] more offline, reopens the receiver of [replay]'s group and requires every message sent,
     * having needed to page past the relay clamp. A device offline longer than MDK's replay lookback catches up
     * differently.
     */
    private suspend fun assertReplayed(
        replay: Pair<EstablishedGroup, List<String>>,
        offlineMillis: Long = 0L,
    ) {
        val (group, sent) = replay
        delay(offlineMillis)
        // Only the reopened receiver's own group reads count, not setup traffic or the sender's runtime.
        val requestsBefore = relay.recordedRequests().size
        val receiver = reopen(group.receiver)
        val recoverStarted = System.nanoTime()
        val recovered = awaitTexts(receiver, group.id, sent.toSet(), REPLAY_TIMEOUT_MILLIS)
        val recoverMillis = (System.nanoTime() - recoverStarted) / NANOS_PER_MILLI
        val missing = sent.filterNot { it in recovered }
        assertTrue(
            "recovered ${recovered.size} of ${sent.size}; missing ${missing.size} " +
                "(${missing.firstOrNull()}..${missing.lastOrNull()}); ${diagnose(receiver, group.id)}",
            missing.isEmpty(),
        )
        assertTrue(
            "the receiver never had to page past the relay clamp, so this run proves nothing",
            relay.recordedRequests().drop(requestsBefore).any { it.has("until") && it.queriesKind(GROUP_MESSAGE_KIND) },
        )
        Log.i(TAG, "replay_qualified messages=${sent.size} recover_ms=$recoverMillis")
    }

    /**
     * A commit that reaches the relay only after the receiver's cursor moved past its timestamp is recovered from
     * the relay's newest events when the relay cannot compare history, and the messages after it decrypt (MDK #2298).
     */
    @Test
    fun epochGapIsRecoveredFromTheNewestEventsWhenComparisonFails() =
        runBlocking<Unit> {
            // The original relay publishes no NIP-11 document. Also allow an explicit opt-in to
            // exercise a relay that advertises NIP-77 but never completes negotiation.
            relay.advertiseComparison = argument("advertiseComparison") == "true"
            val group = establishedGroup()
            val sender = group.sender
            // Isolate the commit in its second. The earlier prefix can prove a larger observed count.
            delay(1_100L)
            sender.runtime.sendText(sender.account.label, group.id, "before-commit")
            delay(1_100L)
            relay.withholdNextPublicationOfKind = GROUP_MESSAGE_KIND
            sender.runtime.updateGroupProfile(sender.account.label, group.id, RENAMED, null)
            val commit = checkNotNull(relay.withheldEventId()) { "the rename commit was not withheld" }
            // Advance beyond both replay and the near-Welcome interval in which deferred envelopes
            // cannot establish a gap. The withheld commit keeps its original timestamp.
            val lookback = argument("lookbackMillis")?.toLong() ?: REPLAY_LOOKBACK_MILLIS
            delay(maxOf(lookback, WELCOME_CLOCK_SKEW_MILLIS + 1_000L))
            val after = (1..POST_COMMIT_MESSAGES).map { "after-commit-$it" }
            after.forEach { sender.runtime.sendText(sender.account.label, group.id, it) }
            val tail = "after-commit-tail"
            sender.runtime.sendText(sender.account.label, group.id, tail)
            delay(UNDECRYPTABLE_SETTLE_MILLIS)
            awaitEpochGap(group.receiver, group.id)
            close(sender)
            close(group.receiver)
            // Sparse history may otherwise be proved by count alone, without a single comparison.
            val partial = !relay.advertiseComparison && argument("partialCommit") != "false"
            relay.releaseWithheld(
                partialUntilComparison = partial,
                afterHistoryRead = partial && argument("partialCommit") != "immediate",
            )
            val receiver = reopen(group.receiver)

            val expected = after.toSet() + tail
            val gapTimeout = argument("gapTimeoutMillis")?.toLong() ?: GAP_TIMEOUT_MILLIS
            val recovered = awaitTexts(receiver, group.id, expected, gapTimeout)
            val status =
                runCatching { receiver.runtime.groupRecoveryStatus(receiver.account.label, group.id) }.getOrNull()
            val notices = runCatching { receiver.runtime.historyNotices(receiver.account.label).size }.getOrNull()
            val gapFacts =
                "recovery_failed=${status?.automaticRecoveryFailed} incomplete=${status?.historyMayBeIncomplete} " +
                    "compared_commit=${relay.compared(commit)} " +
                    "commit_reads=${relay.queriesThatReturned(commit).size} " +
                    "commit_held=${relay.withheldEventId() != null} notices=$notices " +
                    "live_group_deliveries=${relay.liveDeliveries[GROUP_MESSAGE_KIND]?.get()}"
            assertEquals(
                "the messages after the late commit must decrypt; $gapFacts; ${diagnose(receiver, group.id)}",
                expected,
                recovered,
            )
            withTimeout(GAP_TIMEOUT_MILLIS) {
                while (receiver.runtime
                        .groupDetails(receiver.account.label, group.id)
                        .group.name != RENAMED
                ) {
                    delay(POLL_MILLIS)
                }
            }
            assertBoundedCommitRecovery(commit, partial)
        }

    /** Confirm a failed comparison and bounded historical delivery rather than live replay. */
    private fun assertBoundedCommitRecovery(
        commit: String,
        partial: Boolean,
    ) {
        val failures = if (relay.refuseComparison) relay.refusedComparisons() else relay.ignoredComparisons()
        assertTrue("the relay never failed a comparison", failures > 0)
        if (partial) assertTrue("expected a comparison for the late commit", relay.compared(commit))
        val windows = relay.queriesThatReturned(commit)
        assertTrue(
            "expected only bounded group history to return the late commit",
            windows.isNotEmpty() &&
                windows.all { filters -> filters.singleOrNull()?.isBoundedGroupWindow() == true },
        )
        Log.i(TAG, "gap_qualified refused_comparisons=${relay.refusedComparisons()} windows=${windows.size}")
    }

    /**
     * Once an admin's device knows its group moved on without it, MDK refuses that admin's group change as catching up,
     * and after one acknowledgement the same change goes through (MDK #2273). This is the refusal runGroupChange turns
     * into the app-level question. A successful acknowledgement proves the receiver recorded its gap. Reopening that
     * receiver clears its process-local consent, so the first real change must be refused again.
     */
    @Test
    fun catchingUpRefusalIsAcknowledgedForOneChange() =
        runBlocking<Unit> {
            val group = establishedGroup()
            val sender = group.sender
            val receiver = group.receiver
            sender.runtime.promoteAdminDetailed(sender.account.label, group.id, receiver.account.accountIdHex)
            awaitAdmin(receiver, group.id)
            // Near-Welcome traffic may be old history. Wait before creating the signed future-epoch messages.
            delay(WELCOME_CLOCK_SKEW_MILLIS + 1_000L)
            relay.withholdNextPublicationOfKind = GROUP_MESSAGE_KIND
            sender.runtime.updateGroupProfile(sender.account.label, group.id, RENAMED, null)
            checkNotNull(relay.withheldEventId()) { "the rename commit was not withheld" }
            (1..POST_COMMIT_MESSAGES).forEach { sender.runtime.sendText(sender.account.label, group.id, "ahead-$it") }
            val label = receiver.account.label
            // Only this query inspects the native refusal ledger for this group and epoch. Its consent is
            // process-local. Reopen with the commit still withheld to exercise the actual unconsented change.
            awaitEpochGap(receiver, group.id)
            close(receiver)
            val resumed = reopen(receiver)
            val rename = suspend { resumed.runtime.updateGroupProfile(label, group.id, BEHIND_NAME, null) }
            val refusal = runCatching { rename() }.exceptionOrNull()
            assertTrue("a change while behind was not refused as catching up: $refusal", refusal.isCatchingUp())
            assertTrue(
                "acknowledging must find the group catching up",
                resumed.runtime.acknowledgeGroupCatchingUp(receiver.account.label, group.id),
            )
            rename()
            assertEquals(
                BEHIND_NAME,
                resumed.runtime
                    .groupDetails(receiver.account.label, group.id)
                    .group.name,
            )
            Log.i(TAG, "catching_up_qualified")
        }

    /**
     * A recipient lookup that cannot finish is reported as incomplete, never as missing setup, and retrying the same
     * creation afterwards makes exactly one group (MDK #2308).
     */
    @Test
    fun retryAfterAnIncompleteLookupCreatesExactlyOneGroup() =
        runBlocking<Unit> {
            val sender = participant("lookup-sender")
            val recipient = participant("lookup-recipient")
            relay.authRequiredKinds = KEY_PACKAGE_KINDS
            val failure =
                runCatching {
                    createLookupGroup(sender, recipient)
                }.exceptionOrNull()
            assertTrue("$failure", failure is MarmotKitException.DirectoryLookupIncomplete)
            assertEquals(
                AppText.Resource(R.string.error_directory_lookup_incomplete_for, listOf("Recipient")),
                inviteFailureDetail(checkNotNull(failure), { "Recipient" }),
            )
            assertTrue(sender.runtime.chatList(sender.account.label, true).isEmpty())

            relay.authRequiredKinds = emptySet()
            val created = createLookupGroup(sender, recipient)
            withTimeout(INVITE_TIMEOUT_MILLIS) {
                while (recipient.runtime.chatList(recipient.account.label, true).isEmpty()) delay(POLL_MILLIS)
            }
            delay(DUPLICATE_SETTLE_MILLIS)
            assertEquals(listOf(created), sender.runtime.chatList(sender.account.label, true).map { it.groupIdHex })
            assertEquals(
                listOf(created),
                recipient.runtime.chatList(recipient.account.label, true).map { it.groupIdHex },
            )
        }

    /**
     * Healthy peer traffic survives another locally deleted group and a receiver restart on the shipped binding.
     * Native quarantine injection and send-before-drain ordering remain covered by MDK's composed #2318 regressions;
     * this Android check does not pretend that local deletion alone creates a quarantine.
     */
    @Test
    fun healthyAccountReceivesAfterLocalDeletionAndRestart() =
        runBlocking<Unit> {
            val group = establishedGroup()
            val receiver = group.receiver
            val deleted =
                receiver.runtime
                    .createGroup(receiver.account.label, "Deleted fixture", emptyList(), null)
                    .requireCreatedGroupId()
            check(receiver.runtime.deleteGroupLocal(receiver.account.label, deleted))
            repeat(2) { pass ->
                val active = if (pass == 0) receiver else reopen(receiver)
                val incoming = "healthy-incoming-$pass"
                val liveBefore = relay.liveDeliveries[GROUP_MESSAGE_KIND]?.get() ?: 0
                group.sender.runtime.sendText(group.sender.account.label, group.id, incoming)
                val expected = setOf(incoming)
                val observed = awaitTexts(active, group.id, expected, INVITE_TIMEOUT_MILLIS)
                val detail =
                    if (observed == expected) {
                        null
                    } else {
                        val liveAttempts = (relay.liveDeliveries[GROUP_MESSAGE_KIND]?.get() ?: 0) - liveBefore
                        "pass=$pass live_attempts=$liveAttempts ${diagnose(active, group.id)}"
                    }
                assertEquals(detail, expected, observed)
                val outgoing = "healthy-outgoing-$pass"
                active.runtime.sendText(active.account.label, group.id, outgoing)
                assertEquals(
                    setOf(outgoing),
                    awaitTexts(group.sender, group.id, setOf(outgoing), INVITE_TIMEOUT_MILLIS),
                )
                assertTrue(active.runtime.chatList(active.account.label, true).none { it.groupIdHex == deleted })
                close(active)
            }
        }

    /** An optional instrumentation argument, so a debugging run can use smaller counts and waits. */
    private fun argument(name: String): String? = InstrumentationRegistry.getArguments().getString(name)

    /** One generated account in its own runtime and root, so it can go offline independently. */
    private class Participant(
        val root: File,
        val runtime: Marmot,
        val account: AccountSummaryFfi,
    )

    /** A sender and a receiver who share one group, with the receiver's first message already decrypted. */
    private class EstablishedGroup(
        val id: String,
        val sender: Participant,
        val receiver: Participant,
        val extraSenders: List<AccountSummaryFfi>,
    ) {
        /** Every sending account with the runtime that holds it. */
        val senders: List<Pair<AccountSummaryFfi, Marmot>>
            get() = listOf(sender.account to sender.runtime) + extraSenders.map { it to sender.runtime }
    }

    /**
     * Creates the sender, the receiver and [extraSenders] further members in the sender's runtime, and waits until
     * the receiver reads the first message.
     */
    private suspend fun establishedGroup(extraSenders: Int = 0): EstablishedGroup {
        val sender = participant("sender")
        val receiver = participant("receiver")
        val others = List(extraSenders) { sender.runtime.createIdentity(relays, relays) }
        val members = listOf(receiver.account.accountIdHex) + others.map { it.accountIdHex }
        val id = sender.runtime.createGroup(sender.account.label, "Recovery", members, null).requireCreatedGroupId()
        withTimeout(INVITE_TIMEOUT_MILLIS) {
            while (runCatching { receiver.runtime.acceptGroupInvite(receiver.account.label, id) }.isFailure) {
                delay(POLL_MILLIS)
            }
            others.forEach { other ->
                while (runCatching { sender.runtime.acceptGroupInvite(other.label, id) }.isFailure) delay(POLL_MILLIS)
            }
        }
        sender.runtime.sendText(sender.account.label, id, FIRST_MESSAGE)
        val first = awaitTexts(receiver, id, setOf(FIRST_MESSAGE), INVITE_TIMEOUT_MILLIS)
        check(first == setOf(FIRST_MESSAGE)) { "the receiver never read the first message: ${diagnose(receiver, id)}" }
        return EstablishedGroup(id, sender, receiver, others)
    }

    /** Waits until [participant]'s own projection lists it as an admin of [groupId]. */
    private suspend fun awaitAdmin(
        participant: Participant,
        groupId: String,
    ) {
        withTimeout(INVITE_TIMEOUT_MILLIS) {
            val self = participant.account.accountIdHex
            while (participant.runtime
                    .groupDetails(participant.account.label, groupId)
                    .group.admins
                    .none { it.equals(self, ignoreCase = true) }
            ) {
                delay(POLL_MILLIS)
            }
        }
    }

    /** Asks [sender]'s runtime to create the lookup case's group with [recipient]. */
    private suspend fun createLookupGroup(
        sender: Participant,
        recipient: Participant,
    ): String {
        val members = listOf(recipient.account.accountIdHex)
        return sender.runtime.createGroup(sender.account.label, "Lookup", members, null).requireCreatedGroupId()
    }

    /** Only an active native gap can be acknowledged. Both callers then restart to discard that consent. */
    private suspend fun awaitEpochGap(
        receiver: Participant,
        id: String,
    ) {
        val detected =
            withTimeoutOrNull(CATCHING_UP_TIMEOUT_MILLIS) {
                while (!receiver.runtime.acknowledgeGroupCatchingUp(receiver.account.label, id)) delay(POLL_MILLIS)
                true
            }
        assertTrue("no epoch gap for this receiver: ${diagnose(receiver, id)}", detected == true)
    }

    /** True for MDK's refusal of a group change while the device may be behind its group. */
    private fun Throwable?.isCatchingUp(): Boolean = this is MarmotKitException.GroupCatchingUp

    /** The same filter must cover the route and time window without an event-id shortcut. */
    private fun JSONObject.isBoundedGroupWindow(): Boolean =
        queriesKind(GROUP_MESSAGE_KIND) &&
            has("#h") &&
            !has("ids") &&
            optLong("since", -1L) in 0L..optLong("until", -1L) &&
            optInt("limit") in 1..RELAY_CLAMP

    /** True when this request filter asks for [kind]. */
    private fun JSONObject.queriesKind(kind: Int): Boolean {
        val kinds = optJSONArray("kinds") ?: return false
        return (0 until kinds.length()).any { kinds.getInt(it) == kind }
    }

    /** Opens a fresh root and runtime with one generated identity. */
    private suspend fun participant(role: String): Participant {
        val root = File(context.cacheDir, "recovery-qualification-$role-${UUID.randomUUID()}").apply { mkdirs() }
        roots += root
        val runtime = open(root)
        auditEnabled?.let { enabled ->
            runtime.setAuditLogSettings(runtime.auditLogSettings().copy(enabled = enabled))
            assertEquals("Native recovery audit recording", enabled, runtime.auditLogSettings().enabled)
        }
        return Participant(root, runtime, runtime.createIdentity(relays, relays))
    }

    /** Opens and starts a loopback-only runtime on [root]. */
    private suspend fun open(root: File): Marmot =
        Marmot.newWithConfiguration(root.absolutePath, relays, options()).also {
            runtimes += it
            it.start()
        }

    /** The shipped deployment, except that invite trees go to [blossom]: the campaign blocks public servers. */
    private fun options() =
        MarmotOptions(
            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
            deployment = marmotDeploymentWhiteNoise().copy(newGroupMediaEndpoints = listOf(blossom.baseUrl)),
        )

    /** Takes [participant] offline, the way a stopped process is. */
    private suspend fun close(participant: Participant) {
        runtimes -= participant.runtime
        participant.runtime.shutdownAndClose()
    }

    /** Reopens [participant]'s root, the way a relaunched process does. */
    private suspend fun reopen(participant: Participant): Participant {
        val runtime = open(participant.root)
        auditEnabled?.let { enabled ->
            assertEquals("Native recovery audit recording after restart", enabled, runtime.auditLogSettings().enabled)
        }
        return Participant(participant.root, runtime, participant.account)
    }

    /**
     * Waits until [participant]'s timeline holds every text in [expected], and returns the expected texts it holds
     * when the time is up, so a partial recovery fails with what was missing.
     */
    private suspend fun awaitTexts(
        participant: Participant,
        group: String,
        expected: Set<String>,
        timeoutMillis: Long,
    ): Set<String> {
        var seen = emptySet<String>()
        withTimeoutOrNull(timeoutMillis) {
            while (true) {
                seen = timelineTexts(participant, group).intersect(expected)
                if (seen == expected) break
                delay(POLL_MILLIS)
            }
        }
        return seen
    }

    /** Closed facts about what [participant] and the relay hold for [group], for a failure message. */
    private fun diagnose(
        participant: Participant,
        group: String,
    ): String {
        val page =
            runCatching {
                participant.runtime.timelineMessages(
                    participant.account.label,
                    TimelineMessageQueryFfi.page(group, null, null, null, null, null, PAGE),
                )
            }
        val requests = relay.recordedRequests()
        return "timeline=${page.map { it.messages.size }.getOrElse { it.javaClass.simpleName }} " +
            "more=${page.map { it.hasMoreBefore }.getOrNull()} " +
            "kinds=${page.map { p -> p.messages.map { it.kind }.distinct() }.getOrNull()} " +
            "group_published=${relay.publicationAttempts(GROUP_MESSAGE_KIND).size} " +
            "group_stored=${relay.recordedEvents(GROUP_MESSAGE_KIND).size} " +
            "requests=${requests.size} until=${requests.count { it.has("until") }} " +
            "limited=${requests.count { it.has("limit") }} refused=${relay.refusedComparisons()} " +
            "ignored=${relay.ignoredComparisons()} " +
            "group_queries=${relay.answeredQueries(GROUP_MESSAGE_KIND).joinToString(";") { (filters, returned) ->
                filters.joinToString("|") { f ->
                    "since=${f.optLong("since")},until=${f.optLong("until")},limit=${f.optInt("limit")}"
                } + "->$returned"
            }}"
    }

    /** Every decrypted text in [group]'s timeline, read page by page from the newest. */
    private fun timelineTexts(
        participant: Participant,
        group: String,
    ): Set<String> {
        val texts = mutableSetOf<String>()
        var before: ULong? = null
        var beforeId: String? = null
        var more = true
        while (more) {
            val page =
                participant.runtime.timelineMessages(
                    participant.account.label,
                    TimelineMessageQueryFfi.page(group, null, before, beforeId, null, null, PAGE),
                )
            page.messages.forEach { texts += it.plaintext }
            // MDK's cursor orders by time and then id, as the transcript export pages it; many sends share a second.
            val oldest = page.messages.minWithOrNull(compareBy({ it.timelineAt }, { it.messageIdHex }))
            val progressed = oldest != null && (oldest.timelineAt != before || oldest.messageIdHex != beforeId)
            more = page.hasMoreBefore && progressed
            before = oldest?.timelineAt
            beforeId = oldest?.messageIdHex
        }
        return texts
    }

    private companion object {
        const val TAG = "MarmotKitQualification"
        const val RELAY_CLAMP = 500
        const val REPLAY_SENDERS = 6
        const val REPLAY_MESSAGES_PER_SENDER = 100
        const val BEHIND_NAME = "Renamed while behind"
        const val LONG_OFFLINE_MILLIS = 150_000L
        const val WELCOME_CLOCK_SKEW_MILLIS = 300_000L
        const val CATCHING_UP_TIMEOUT_MILLIS = 60_000L
        const val SINGLE_SENDER_MESSAGES = 600

        /** More than the 8 distinct undecryptable envelopes MDK's epoch-stall detector needs to arm recovery. */
        const val POST_COMMIT_MESSAGES = 10
        const val GROUP_MESSAGE_KIND = 445
        val KEY_PACKAGE_KINDS = setOf(443, 30443)
        const val RENAMED = "Recovered name"
        const val FIRST_MESSAGE = "first"
        const val PAGE = 200u
        const val INVITE_TIMEOUT_MILLIS = 60_000L
        const val REPLAY_TIMEOUT_MILLIS = 300_000L
        const val GAP_TIMEOUT_MILLIS = 180_000L
        const val UNDECRYPTABLE_SETTLE_MILLIS = 3_000L

        /** Longer than MDK's 120-second relay rebuild lookback. */
        const val REPLAY_LOOKBACK_MILLIS = 125_000L
        const val DUPLICATE_SETTLE_MILLIS = 3_000L
        const val POLL_MILLIS = 250L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
