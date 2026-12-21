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
    /** Verifies FFI projections keep only UI-safe fields and map sizeClass presence to sizeRefused. */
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
        assertEquals(ExpiredInviteRecord("cust-1", GROUP, "CC", ownDevice = true, availableUntil = 500L), expired)
    }

    /** Verifies group-scoped filtering and per-recipient aggregation for pending Welcomes and expired invitations. */
    @Test
    fun loadingFiltersByGroupAndAggregatesPerInvitee() {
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
        assertTrue(pending.getValue("aa").sizeRefused)
        assertEquals(250L, pending.getValue("aa").recordedAt)

        val expired =
            currentExpiredInvites(
                listOf(
                    ExpiredInviteRecord("c1", GROUP, "CC", ownDevice = false, availableUntil = 100L),
                    ExpiredInviteRecord("c2", GROUP.uppercase(), " cc ", ownDevice = true, availableUntil = 300L),
                    ExpiredInviteRecord("c1", GROUP, "cc", ownDevice = false, availableUntil = 200L),
                    ExpiredInviteRecord("c3", "other", "dd", ownDevice = false, availableUntil = 400L),
                ),
                GROUP,
            )
        assertEquals(setOf("cc"), expired.keys)
        assertEquals(listOf("c1", "c2"), expired.getValue("cc").custodyIds)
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
            // Self row never gets any notice even when pending has an entry.
            assertNull(memberInviteNotice(deliveries, holder, "SELF", isSelf = true, mutationPending = false))
            // Tracked delivery suppresses legacy pending Welcome (deduplication).
            assertNull(memberInviteNotice(deliveries, holder, "AA", isSelf = false, mutationPending = false))
            // Legacy pending Welcome without delivery record surfaces its sizeRefused state.
            assertEquals(
                GroupInviteNotice.WelcomePending(sizeRefused = true),
                memberInviteNotice(deliveries, holder, "BB", isSelf = false, mutationPending = false),
            )
            // Pending roster change suppresses legacy pending Welcome.
            assertNull(memberInviteNotice(deliveries, holder, "BB", isSelf = false, mutationPending = true))
            // Unsuperseded expired invitation wins over older delivery record AND pending roster mutation.
            assertEquals(
                GroupInviteNotice.Expired(listOf("c-exp")),
                memberInviteNotice(deliveries, holder, "CC", isSelf = false, mutationPending = true),
            )
            // Own-device expired invitation never attaches to a member row.
            assertNull(memberInviteNotice(deliveries, holder, "own", isSelf = false, mutationPending = false))
        }

    /**
     * Verifies a stale expired custody record from an earlier invite never clobbers a re-invited member's newer live
     * invitation, and instead moves below the roster as a dismissible superseded row.
     */
    @Test
    fun staleExpiredRecordDoesNotClobberReinvitedLiveInvitation() =
        runBlocking {
            val holder =
                loadedHolder(
                    pending = listOf(PendingWelcomeRecord(GROUP, "bb", sizeRefused = false, recordedAt = 2_000L)),
                    expired =
                        listOf(
                            ExpiredInviteRecord("c-old-aa", GROUP, "aa", ownDevice = false, availableUntil = 2_000L),
                            ExpiredInviteRecord("c-old-bb", GROUP, "bb", ownDevice = false, availableUntil = 2_000L),
                            ExpiredInviteRecord("c-live-cc", GROUP, "cc", ownDevice = false, availableUntil = 2_000L),
                        ),
                    roster = listOf("aa", "bb", "cc"),
                )
            val deliveries =
                mapOf(
                    "aa" to delivery("aa", InviteDeliveryStatus.SENDING, createdAt = 2_500L),
                    "cc" to delivery("cc", InviteDeliveryStatus.SENDING, createdAt = 1_500L),
                )
            // AA was removed and re-invited with a newer tracked delivery: member row keeps delivery note.
            assertNull(memberInviteNotice(deliveries, holder, "aa", isSelf = false, mutationPending = false))
            // BB was removed and re-invited with a newer legacy pending Welcome: member row keeps WelcomePending.
            assertEquals(
                GroupInviteNotice.WelcomePending(sizeRefused = false),
                memberInviteNotice(deliveries, holder, "bb", isSelf = false, mutationPending = false),
            )
            // CC's delivery is older than its expiry deadline: Expired still wins on CC's member row.
            assertEquals(
                GroupInviteNotice.Expired(listOf("c-live-cc")),
                memberInviteNotice(deliveries, holder, "cc", isSelf = false, mutationPending = false),
            )

            val placement = expiredInvitePlacement(holder, deliveries, listOf("aa", "bb", "cc"), selfIdHex = "self")
            assertEquals(setOf("cc"), placement.onRoster)
            assertEquals(
                listOf(
                    ExpiredInviteRow("aa", "aa", ExpiredInviteRowKind.SUPERSEDED),
                    ExpiredInviteRow("bb", "bb", ExpiredInviteRowKind.SUPERSEDED),
                ),
                placement.belowRoster,
            )
            assertEquals(3, placement.count)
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
            // Remove "removed" from the live roster before the next expired read finishes.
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
            // Count equals exact onRoster + belowRoster; "removed" waits for the next read.
            assertEquals(3, placement.count)
        }

    /** Verifies a stalled pending read never blocks expired reads, dismissal, or expired reconciliation. */
    @Test
    fun hangingPendingReadNeverBlocksExpiredReadOrDismissal() =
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
            val stuckPending = launch(start = CoroutineStart.UNDISPATCHED) { holder.refreshPending() }
            yield()
            assertEquals(1, pendingCalls.get())

            // Expired read and dismissal complete immediately while pending read is still suspended.
            holder.refreshExpired()
            assertEquals(setOf("aa"), holder.expired.keys)
            assertEquals(ExpiredInviteDismissal.DISMISSED, holder.dismiss("aa"))
            assertTrue(holder.expired.isEmpty())
            assertEquals(1, pendingCalls.get())

            pendingGate.complete(listOf(PendingWelcomeRecord(GROUP, "bb", sizeRefused = false, recordedAt = 100L)))
            stuckPending.join()
            assertEquals(setOf("bb"), holder.pending.keys)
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
            // Row stays visible and disabled in dismissing while in flight; duplicate dismiss is ignored.
            assertTrue("aa" in holder.dismissing)
            assertTrue("aa" in holder.expired)
            assertEquals(ExpiredInviteDismissal.ABANDONED, holder.dismiss("aa"))

            gate.complete(Unit)
            job.join()
            assertEquals(listOf("c1", "c2"), dismissedIds)
            assertTrue(holder.dismissing.isEmpty())
            assertTrue(holder.expired.isEmpty())
            assertEquals(0, pendingCalls.get())

            // A fresh holder built against the same durable store sees no expired invitations.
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
            // Concurrent dismissal on another device: call throws NotFound, but re-read no longer lists c1.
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

            // Real failure: call throws and re-read still lists c2.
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

            // Ownership flips false mid-multi-device dismissal: remaining custody IDs are skipped.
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

    /** Verifies account/group/runtime ownership fences late reads and stops observe and reconcile loops. */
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

            // Reconcile polls independently on interval and exits when ownership flips false.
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

    /** Builds an [InviteDeliveryRecord] with optional [createdAt] timestamp. */
    private fun delivery(
        recipient: String,
        status: InviteDeliveryStatus,
        createdAt: Long = 0L,
    ): InviteDeliveryRecord = InviteDeliveryRecord(GROUP, recipient, status, createdAt = createdAt)

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val INTERVAL_MS = 30_000L
    }
}
