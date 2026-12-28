package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppExpiredInvitationFfi
import dev.ipf.marmotkit.EventSizeClassFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.InviteDeliveryFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PendingWelcomeDeliveryFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for [GroupInviteNotices], notice precedence, placement, independent locks, and dismissal. */
class GroupInviteNoticesTest {
    /** Verifies FFI projections keep only UI-safe fields and map sizeClass presence and commit id. */
    @Test
    fun ffiProjectionsMapPendingWelcomesAndExpiredInvitations() {
        val pendingUnknown =
            PendingWelcomeDeliveryFfi(GROUP, "msg-1", "AA", 100uL, null).toRecord()
        val pendingTooLarge =
            PendingWelcomeDeliveryFfi(GROUP, "msg-2", "BB", 200uL, EventSizeClassFfi.OVER4_MIB).toRecord()
        assertEquals(PendingWelcomeRecord(GROUP, "AA", sizeRefused = false, recordedAt = 100L), pendingUnknown)
        assertEquals(PendingWelcomeRecord(GROUP, "BB", sizeRefused = true, recordedAt = 200L), pendingTooLarge)

        val expired =
            AppExpiredInvitationFfi(
                custodyId = "cust-1",
                groupIdHex = GROUP,
                inviteeAccountIdHex = "CC",
                keyPackageEventIdHex = "kp-1",
                commitIdHex = "commit-1",
                targetEpoch = 4uL,
                leafIndex = 2u,
                isOwnDevice = true,
                releasedAt = 100uL,
                availableUntil = 500uL,
                observedAt = 510uL,
            ).toRecord()
        assertEquals(
            ExpiredInviteRecord(
                custodyId = "cust-1",
                groupIdHex = GROUP,
                inviteeHex = "CC",
                ownDevice = true,
                availableUntil = 500L,
                commitIdHex = "commit-1",
            ),
            expired,
        )
    }

    /** Verifies group-scoped filtering and canonical normalized hex aggregation for pending and expired records. */
    @Test
    fun loadingFiltersByGroupAndStoresCanonicalHexKeys() {
        val pending =
            currentPendingWelcomes(
                listOf(
                    PendingWelcomeRecord(GROUP, " AA ", sizeRefused = false, recordedAt = 100L),
                    PendingWelcomeRecord(GROUP.uppercase(), "aa", sizeRefused = true, recordedAt = 250L),
                    PendingWelcomeRecord("other", "bb", sizeRefused = true, recordedAt = 300L),
                ),
                GROUP,
            )
        assertEquals(setOf("aa"), pending.keys)
        assertEquals("aa", pending.getValue("aa").recipientHex)
        assertTrue(pending.getValue("aa").sizeRefused)
        assertEquals(250L, pending.getValue("aa").recordedAt)

        val expired =
            currentExpiredInvites(
                listOf(
                    expiredRecord("c1", " CC ", availableUntil = 100L, commitIdHex = "AA11"),
                    ExpiredInviteRecord("c2", GROUP.uppercase(), "cc", ownDevice = true, availableUntil = 300L),
                    expiredRecord("c1", "cc", availableUntil = 200L),
                    ExpiredInviteRecord("c3", "other", "dd", ownDevice = false, availableUntil = 400L),
                ),
                GROUP,
            )
        assertEquals(setOf("cc"), expired.keys)
        assertEquals("cc", expired.getValue("cc").inviteeHex)
        assertEquals(listOf("c1", "c2"), expired.getValue("cc").custodyIds)
        assertEquals(setOf("aa11"), expired.getValue("cc").commitIds)
        assertTrue(expired.getValue("cc").ownDevice)
        assertEquals(300L, expired.getValue("cc").availableUntil)
    }

    /** Verifies precedence: self gets null, unsuperseded expired wins, delivery suppresses legacy pending Welcome. */
    @Test
    fun memberInviteNoticeEnforcesPrecedenceAndDeduplication() =
        runBlocking {
            val holder =
                loadedHolder(
                    pending =
                        listOf(
                            PendingWelcomeRecord(GROUP, "aa", sizeRefused = false, recordedAt = 100L),
                            PendingWelcomeRecord(GROUP, "bb", sizeRefused = true, recordedAt = 100L),
                            PendingWelcomeRecord(GROUP, "self", sizeRefused = true, recordedAt = 100L),
                        ),
                    expired =
                        listOf(
                            ExpiredInviteRecord("c-exp", GROUP, "cc", ownDevice = false, availableUntil = 200L),
                            ExpiredInviteRecord("c-own", GROUP, "own", ownDevice = true, availableUntil = 200L),
                        ),
                )
            val deliveries =
                mapOf(
                    "aa" to delivery("aa", InviteDeliveryStatus.DELAYED, createdAt = 100L),
                    "cc" to delivery("cc", InviteDeliveryStatus.RELAY_STORED, createdAt = 150L),
                )
            assertNull(memberInviteNotice(deliveries, holder, "SELF", isSelf = true, mutationPending = false))
            assertNull(memberInviteNotice(deliveries, holder, "AA", isSelf = false, mutationPending = false))
            assertEquals(
                GroupInviteNotice.WelcomePending(sizeRefused = true),
                memberInviteNotice(deliveries, holder, "BB", isSelf = false, mutationPending = false),
            )
            assertNull(memberInviteNotice(deliveries, holder, "BB", isSelf = false, mutationPending = true))
            assertEquals(
                GroupInviteNotice.Expired(listOf("c-exp")),
                memberInviteNotice(deliveries, holder, "CC", isSelf = false, mutationPending = true),
            )
            assertNull(memberInviteNotice(deliveries, holder, "own", isSelf = false, mutationPending = false))
        }

    /**
     * Verifies stale expired records never clobber a re-invited member's live invitation (including Waiting with empty
     * devices, queued re-invites, newer delivery timestamps, and different commit ids), are excluded from placement
     * and Overview count, and cannot be falsely superseded by a backfilled legacy PendingWelcome timestamp.
     */
    @Test
    fun staleExpiredRecordDoesNotClobberReinvitedLiveInvitation() =
        runBlocking {
            val holder =
                loadedHolder(
                    pending =
                        listOf(
                            // Backfilled repair-index timestamp after availableUntil must not supersede own expiry.
                            PendingWelcomeRecord(GROUP, "legacy", sizeRefused = false, recordedAt = 2_500L),
                        ),
                    expired =
                        listOf(
                            expiredRecord("c-wait", "wait", availableUntil = 2_000L),
                            expiredRecord("c-queued", "queued", availableUntil = 2_000L),
                            expiredRecord("c-commit", "commit", availableUntil = 2_000L, commitIdHex = "commit-old"),
                            expiredRecord("c-newer", "newer", availableUntil = 2_000L),
                            expiredRecord("c-legacy", "legacy", availableUntil = 2_000L),
                            expiredRecord("c-live", "live", availableUntil = 2_000L),
                        ),
                    roster = listOf("wait", "queued", "commit", "newer", "legacy", "live"),
                )
            val deliveries =
                mapOf(
                    // Waiting delivery with devices = emptyList() -> createdAt == 0L still supersedes old expiry.
                    "wait" to delivery("wait", InviteDeliveryStatus.QUEUED, createdAt = 0L),
                    "commit" to delivery("commit", InviteDeliveryStatus.SENDING, inviteIdHex = "commit-new"),
                    "newer" to delivery("newer", InviteDeliveryStatus.SENDING, createdAt = 2_500L),
                    "live" to delivery("live", InviteDeliveryStatus.SENDING, createdAt = 1_500L),
                )
            val queued = listOf("QUEUED")

            assertNull(memberInviteNotice(deliveries, holder, "wait", false, mutationPending = false, queued))
            assertNull(memberInviteNotice(deliveries, holder, "queued", false, mutationPending = false, queued))
            assertNull(memberInviteNotice(deliveries, holder, "commit", false, mutationPending = false, queued))
            assertNull(memberInviteNotice(deliveries, holder, "newer", false, mutationPending = false, queued))
            // Backfilled legacy PendingWelcome must NOT falsely supersede its own expired invitation.
            assertEquals(
                GroupInviteNotice.Expired(listOf("c-legacy")),
                memberInviteNotice(deliveries, holder, "legacy", false, mutationPending = false, queued),
            )
            assertEquals(
                GroupInviteNotice.Expired(listOf("c-live")),
                memberInviteNotice(deliveries, holder, "live", false, mutationPending = false, queued),
            )

            // Superseded expired records are excluded from both belowRoster and Overview count.
            val roster = listOf("wait", "queued", "commit", "newer", "legacy", "live")
            val placement =
                expiredInvitePlacement(holder, deliveries, roster, selfIdHex = "self", queuedInviteRefs = queued)
            assertEquals(setOf("legacy", "live"), placement.onRoster)
            assertTrue(placement.belowRoster.isEmpty())
            assertEquals(2, placement.count)
        }

    /** Verifies placement routes on-roster, off-roster, own-device, and recently-removed members consistently. */
    @Test
    fun placementMatchesVisibleDismissActionsAndSuppressesRecentlyRemovedFlash() =
        runBlocking {
            val roster = mutableListOf("on", "removed")
            val holder =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { emptyList() },
                    readExpired = {
                        listOf(
                            ExpiredInviteRecord("c1", GROUP, "on", ownDevice = false, availableUntil = 100L),
                            ExpiredInviteRecord("c2", GROUP, "removed", ownDevice = false, availableUntil = 100L),
                            ExpiredInviteRecord("c3", GROUP, "off", ownDevice = false, availableUntil = 100L),
                            ExpiredInviteRecord("c4", GROUP, "self", ownDevice = false, availableUntil = 100L),
                        )
                    },
                    dismissCustody = {},
                    rosterIds = { roster.toList() },
                    owns = { true },
                )
            holder.refreshExpired()
            roster.remove("removed")
            val placement = expiredInvitePlacement(holder, emptyMap(), roster, selfIdHex = "SELF")
            assertEquals(setOf("on"), placement.onRoster)
            assertEquals(
                listOf(
                    ExpiredInviteRow("off", "off", ExpiredInviteRowKind.OFF_ROSTER),
                    ExpiredInviteRow("self", "self", ExpiredInviteRowKind.OWN_DEVICE),
                ),
                placement.belowRoster,
            )
            assertEquals(3, placement.count)
        }

    /** Verifies below-roster avatar fetch allows own-device rows and blocks remote fetch when media is blocked. */
    @Test
    fun allowExpiredInviteAvatarFetchRespectsOwnDeviceAndMediaBlock() {
        assertTrue(allowExpiredInviteAvatarFetch(ownDevice = true, automaticMediaBlocked = true))
        assertTrue(allowExpiredInviteAvatarFetch(ownDevice = true, automaticMediaBlocked = false))
        assertTrue(allowExpiredInviteAvatarFetch(ownDevice = false, automaticMediaBlocked = false))
        assertFalse(allowExpiredInviteAvatarFetch(ownDevice = false, automaticMediaBlocked = true))
    }

    /** Verifies Overview hides expired-invite notices whenever the roster is unavailable (lists == null). */
    @Test
    fun placementIsEmptyWhenRosterIsUnavailable() =
        runBlocking {
            val holder =
                loadedHolder(
                    expired =
                        listOf(
                            ExpiredInviteRecord("c1", GROUP, "aa", ownDevice = false, availableUntil = 100L),
                            ExpiredInviteRecord("c2", GROUP, "self", ownDevice = true, availableUntil = 100L),
                        ),
                )
            val placement = expiredInvitePlacement(holder, emptyMap(), rosterIds = null, selfIdHex = "self")
            assertEquals(ExpiredInvitePlacement.EMPTY, placement)
            assertEquals(0, placement.count)
            assertTrue(placement.belowRoster.isEmpty())
        }

    /** Verifies a stalled pending read never blocks expired reads, dismissal, or subscription teardown/reconnect. */
    @Test
    fun hangingPendingReadNeverBlocksExpiredReadDismissalOrSubscriptionTeardown() =
        runBlocking {
            val pendingGate = CompletableDeferred<List<PendingWelcomeRecord>>()
            val store = mutableListOf(ExpiredInviteRecord("c1", GROUP, "aa", ownDevice = false, availableUntil = 100L))
            val pendingCalls = AtomicInteger()
            val holder =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = {
                        pendingCalls.incrementAndGet()
                        pendingGate.await()
                    },
                    readExpired = { store.toList() },
                    dismissCustody = { id -> store.removeAll { it.custodyId == id } },
                    owns = { true },
                )
            val stuckPending = launch(start = CoroutineStart.UNDISPATCHED) { holder.requestPending() }
            yield()
            assertEquals(1, pendingCalls.get())

            // observe returns immediately when the event stream closes, even while readPending is hung.
            val events = ArrayDeque(listOf("hit", null))
            val triggered = AtomicInteger()
            holder.observe({ events.removeFirstOrNull() }, { it == "hit" }) { triggered.incrementAndGet() }
            assertEquals(1, triggered.get())

            // Expired read and dismissal also complete immediately while pending read stays hung.
            holder.refreshExpired()
            assertEquals(setOf("aa"), holder.expired.keys)
            assertEquals(ExpiredInviteDismissal.DISMISSED, holder.dismiss("aa"))
            assertTrue(holder.expired.isEmpty())
            assertEquals(1, pendingCalls.get())

            pendingGate.complete(listOf(PendingWelcomeRecord(GROUP, "bb", sizeRefused = false, recordedAt = 100L)))
            stuckPending.join()
            assertEquals(setOf("bb"), holder.pending.keys)
        }

    /** Verifies cancelling a waiting SingleFlightRead caller never drops another caller's coalesced trigger. */
    @Test
    fun cancellingWaitingRequestNeverDropsCoalescedTrailingRead() =
        runBlocking {
            val firstGate = CompletableDeferred<List<PendingWelcomeRecord>>()
            val calls = AtomicInteger()
            val holder =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = {
                        if (calls.incrementAndGet() == 1) {
                            firstGate.await()
                        } else {
                            listOf(PendingWelcomeRecord(GROUP, "second", sizeRefused = false, recordedAt = 200L))
                        }
                    },
                    readExpired = { emptyList() },
                    dismissCustody = {},
                    owns = { true },
                )
            val first = launch(start = CoroutineStart.UNDISPATCHED) { holder.requestPending() }
            val cancelledWaiter = launch(start = CoroutineStart.UNDISPATCHED) { holder.requestPending() }
            val survivingWaiter = launch(start = CoroutineStart.UNDISPATCHED) { holder.requestPending() }
            yield()
            cancelledWaiter.cancel()
            cancelledWaiter.join()

            firstGate.complete(listOf(PendingWelcomeRecord(GROUP, "first", sizeRefused = false, recordedAt = 100L)))
            first.join()
            survivingWaiter.join()
            assertEquals(2, calls.get())
            assertEquals(setOf("second"), holder.pending.keys)
        }

    /** Verifies failed advisory reads preserve existing state independently for pending and expired maps. */
    @Test
    fun failedReadsPreservePriorStateIndependently() =
        runBlocking {
            var failPending = false
            var failExpired = false
            val holder =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = {
                        check(!failPending) { "pending read failed" }
                        listOf(PendingWelcomeRecord(GROUP, "aa", sizeRefused = false, recordedAt = 100L))
                    },
                    readExpired = {
                        check(!failExpired) { "expired read failed" }
                        listOf(ExpiredInviteRecord("c1", GROUP, "bb", ownDevice = false, availableUntil = 200L))
                    },
                    dismissCustody = {},
                    owns = { true },
                )
            holder.requestAll()
            assertEquals(setOf("aa"), holder.pending.keys)
            assertEquals(setOf("bb"), holder.expired.keys)

            failPending = true
            failExpired = true
            holder.requestAll()
            assertEquals(setOf("aa"), holder.pending.keys)
            assertEquals(setOf("bb"), holder.expired.keys)
        }

    /** Verifies multi-device dismissal dismisses every custody id, never touches pending, and persists in store. */
    @Test
    fun multiDeviceDismissalPersistsAndClearsDismissingFlag() =
        runBlocking {
            val store =
                mutableListOf(
                    ExpiredInviteRecord("c1", GROUP, "aa", ownDevice = false, availableUntil = 100L),
                    ExpiredInviteRecord("c2", GROUP, "aa", ownDevice = false, availableUntil = 150L),
                )
            val dismissedIds = mutableListOf<String>()
            val pendingCalls = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val holder =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = {
                        pendingCalls.incrementAndGet()
                        emptyList()
                    },
                    readExpired = { store.toList() },
                    dismissCustody = { id ->
                        if (id == "c1") gate.await()
                        dismissedIds += id
                        store.removeAll { it.custodyId == id }
                    },
                    owns = { true },
                )
            holder.refreshExpired()
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    assertEquals(ExpiredInviteDismissal.DISMISSED, holder.dismiss("AA"))
                }
            yield()
            assertTrue("aa" in holder.dismissing)
            assertTrue("aa" in holder.expired)
            assertEquals(ExpiredInviteDismissal.ABANDONED, holder.dismiss("aa"))

            gate.complete(Unit)
            job.join()
            assertEquals(listOf("c1", "c2"), dismissedIds)
            assertTrue(holder.dismissing.isEmpty())
            assertTrue(holder.expired.isEmpty())
            assertEquals(0, pendingCalls.get())

            val restarted =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { emptyList() },
                    readExpired = { store.toList() },
                    dismissCustody = {},
                    owns = { true },
                )
            restarted.refreshExpired()
            assertTrue(restarted.expired.isEmpty())
        }

    /** Verifies a throwing dismiss succeeds if the re-read dropped the record, and fails if it remains listed. */
    @Test
    fun dismissalResultIsJudgedByRereadAndRespectsOwnership() =
        runBlocking {
            val store = mutableListOf(ExpiredInviteRecord("c1", GROUP, "aa", ownDevice = false, availableUntil = 100L))
            val concurrent =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { emptyList() },
                    readExpired = { store.toList() },
                    dismissCustody = {
                        store.clear()
                        error("NotFound")
                    },
                    owns = { true },
                )
            concurrent.refreshExpired()
            assertEquals(ExpiredInviteDismissal.DISMISSED, concurrent.dismiss("aa"))

            val failing =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { emptyList() },
                    readExpired = {
                        listOf(ExpiredInviteRecord("c2", GROUP, "bb", ownDevice = false, availableUntil = 100L))
                    },
                    dismissCustody = { error("io failure") },
                    owns = { true },
                )
            failing.refreshExpired()
            assertEquals(ExpiredInviteDismissal.FAILED, failing.dismiss("bb"))
            assertTrue("bb" in failing.expired)

            val owned = AtomicBoolean(true)
            val called = mutableListOf<String>()
            val fenced =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { emptyList() },
                    readExpired = {
                        listOf(
                            ExpiredInviteRecord("c3", GROUP, "cc", ownDevice = false, availableUntil = 100L),
                            ExpiredInviteRecord("c4", GROUP, "cc", ownDevice = false, availableUntil = 150L),
                        )
                    },
                    dismissCustody = { id ->
                        called += id
                        owned.set(false)
                    },
                    owns = { owned.get() },
                )
            fenced.refreshExpired()
            assertEquals(ExpiredInviteDismissal.ABANDONED, fenced.dismiss("cc"))
            assertEquals(listOf("c3"), called)
            assertTrue(fenced.dismissing.isEmpty())
        }

    /** Verifies event filter accepts only WelcomeDeliveryPending and InviteDeliveryChanged for this account/group. */
    @Test
    fun eventFilterMatchesOnlyThisAccountAndGroupAndIgnoresGroupEvent() {
        val welcomeMatch =
            MarmotEventFfi.WelcomeDeliveryPending("acc", ACCOUNT, GROUP.uppercase(), "m1", "aa", null)
        val welcomeOtherAccount =
            MarmotEventFfi.WelcomeDeliveryPending("acc", "other", GROUP, "m1", "aa", null)
        val welcomeOtherGroup =
            MarmotEventFfi.WelcomeDeliveryPending("acc", ACCOUNT, "ffff", "m1", "aa", null)
        val deliveryMatch =
            MarmotEventFfi.InviteDeliveryChanged(
                accountIdHex = "acc",
                accountLabel = ACCOUNT,
                delivery =
                    InviteDeliveryFfi(
                        groupIdHex = GROUP.uppercase(),
                        recipientHex = "aa",
                        inviteIdHex = null,
                        state = InviteDeliveryStateFfi.Waiting,
                        deviceCount = 1u,
                        acceptedDeviceCount = 0u,
                        devices = emptyList(),
                    ),
            )
        val groupEvent = MarmotEventFfi.GroupEvent("acc", ACCOUNT, GROUP, GroupEventKindFfi.GroupCreated)

        assertTrue(welcomeMatch.changesPendingWelcomes(ACCOUNT, GROUP))
        assertFalse(welcomeOtherAccount.changesPendingWelcomes(ACCOUNT, GROUP))
        assertFalse(welcomeOtherGroup.changesPendingWelcomes(ACCOUNT, GROUP))
        assertTrue(deliveryMatch.changesPendingWelcomes(ACCOUNT, GROUP))
        assertFalse(groupEvent.changesPendingWelcomes(ACCOUNT, GROUP))
    }

    /** Verifies account/group/runtime ownership fences late reads and stops reconcile immediately without sleeping. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun ownershipFencesLateReadsAndStopsReconcile() =
        runTest {
            val ownedA = AtomicBoolean(true)
            val latePending = CompletableDeferred<List<PendingWelcomeRecord>>()
            val holderA =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { latePending.await() },
                    readExpired = { emptyList() },
                    dismissCustody = {},
                    owns = { ownedA.get() },
                )
            val pendingJob = launch(start = CoroutineStart.UNDISPATCHED) { holderA.refreshPending() }
            ownedA.set(false)
            latePending.complete(listOf(PendingWelcomeRecord(GROUP, "aa", sizeRefused = false, recordedAt = 100L)))
            pendingJob.join()
            assertTrue(holderA.pending.isEmpty())

            val ownedB = AtomicBoolean(true)
            val expiredReads = AtomicInteger()
            val holderB =
                GroupInviteNotices(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPending = { awaitCancellation() },
                    readExpired = {
                        expiredReads.incrementAndGet()
                        listOf(ExpiredInviteRecord("c1", GROUP, "aa", ownDevice = false, availableUntil = 100L))
                    },
                    dismissCustody = {},
                    owns = { ownedB.get() },
                )
            val loop = launch { holderB.reconcile(INTERVAL_MS) }
            runCurrent()
            assertEquals(1, expiredReads.get())
            assertEquals(setOf("aa"), holderB.expired.keys)
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(2, expiredReads.get())
            ownedB.set(false)
            loop.cancel()
            advanceTimeBy(INTERVAL_MS * 5)
            assertEquals(2, expiredReads.get())
        }

    /** Builds a loaded [GroupInviteNotices] fixture for pure precedence and placement tests. */
    private suspend fun loadedHolder(
        pending: List<PendingWelcomeRecord> = emptyList(),
        expired: List<ExpiredInviteRecord> = emptyList(),
        roster: List<String> = emptyList(),
    ): GroupInviteNotices =
        GroupInviteNotices(
            accountRef = ACCOUNT,
            groupIdHex = GROUP,
            readPending = { pending },
            readExpired = { expired },
            dismissCustody = {},
            rosterIds = { roster },
            owns = { true },
        ).also {
            it.refreshPending()
            it.refreshExpired()
        }

    /** Builds an [ExpiredInviteRecord] for [GROUP] with optional [commitIdHex]. */
    private fun expiredRecord(
        custodyId: String,
        inviteeHex: String,
        availableUntil: Long = 100L,
        ownDevice: Boolean = false,
        commitIdHex: String? = null,
    ): ExpiredInviteRecord = ExpiredInviteRecord(custodyId, GROUP, inviteeHex, ownDevice, availableUntil, commitIdHex)

    /** Builds an [InviteDeliveryRecord] with optional [createdAt] timestamp and [inviteIdHex]. */
    private fun delivery(
        recipient: String,
        status: InviteDeliveryStatus,
        createdAt: Long = 0L,
        inviteIdHex: String? = null,
    ): InviteDeliveryRecord =
        InviteDeliveryRecord(
            groupIdHex = GROUP,
            recipientHex = recipient,
            status = status,
            createdAt = createdAt,
            inviteIdHex = inviteIdHex,
        )

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val INTERVAL_MS = 30_000L
    }
}
