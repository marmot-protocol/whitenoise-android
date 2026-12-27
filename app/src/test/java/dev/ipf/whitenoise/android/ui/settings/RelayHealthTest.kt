package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayCapabilitiesSummaryFfi
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayListPresenceFfi
import dev.ipf.marmotkit.RelayLivenessFfi
import dev.ipf.marmotkit.RelayNip11StatusFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayStatusFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How Relays reads MDK's relay health: row statuses, matching and the inbox check. */
class RelayHealthTest {
    /** The hub shows confirmed critical and warning states, while healthy and notice-only states stay quiet. */
    @Test fun inboxWarningSubtitleUsesTheMostSevereCurrentWarning() {
        val notice = warning(RelayWarningKindFfi.SINGLE_INBOX_RELAY, RelayWarningSeverityFfi.NOTICE)
        val failing = warning()
        val critical = warning(RelayWarningKindFfi.INBOX_LIST_EMPTY, RelayWarningSeverityFfi.CRITICAL)
        assertNull(health().inboxWarningTitleRes())
        assertNull(health(warnings = listOf(notice)).inboxWarningTitleRes())
        assertEquals(R.string.relay_health_failing_title, health(warnings = listOf(failing)).inboxWarningTitleRes())
        assertEquals(
            R.string.relay_health_unreachable_title,
            health(warnings = listOf(failing, critical)).inboxWarningTitleRes(),
        )
    }

    /** MarmotKit 0.25.0's warnings title the hub; every inbox relay offline reads as unreachable. */
    @Test fun newWarningKindsTitleTheHub() {
        val offline = warning(RelayWarningKindFfi.ALL_INBOX_RELAYS_UNREACHABLE, RelayWarningSeverityFfi.CRITICAL)
        val pow = warning(RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW)
        val many = warning(RelayWarningKindFfi.TOO_MANY_RELAYS, RelayWarningSeverityFfi.NOTICE)
        val critical = health(warnings = listOf(pow, offline))
        assertEquals(R.string.relay_health_unreachable_title, critical.inboxWarningTitleRes())
        assertEquals(R.string.relay_health_pow_title, health(warnings = listOf(many, pow)).inboxWarningTitleRes())
        assertNull(health(warnings = listOf(many)).inboxWarningTitleRes())
    }

    /** An in-progress check can finish without a health change event, so the prior verdict stays visible. */
    @Test fun inboxWarningSubtitleKeepsTheLastVerdictDuringARecheck() {
        val row = healthRow(state = RelayHealthStateFfi.FAILING, checkedAtUnix = CHECKED_AT, checking = true)
        val report = health(rows = listOf(row), warnings = listOf(warning(relays = listOf(row.url))))
        assertEquals(R.string.relay_health_failing_title, report.inboxWarningTitleRes())
    }

    /** A relay MDK has not checked shows only its connection state. */
    @Test fun uncheckedRowShowsItsConnection() {
        assertEquals(listOf(R.string.relay_health_connected), healthRow().statusLines())
        assertEquals(emptyList<Int>(), healthRow(liveness = RelayStatusFfi.UNKNOWN).statusLines())
    }

    /** A checked inbox relay adds the verdict after its connection, and a running check replaces the verdict. */
    @Test fun checkedRowAddsTheVerdictUnlessACheckIsRunning() {
        val refused = healthRow(state = RelayHealthStateFfi.FAILING, fault = RelayHealthFaultFfi.PAYMENT_REQUIRED)
        assertEquals(
            listOf(R.string.relay_health_connected, R.string.relay_health_inbox_refused),
            refused.statusLines(),
        )
        assertEquals(
            listOf(R.string.relay_health_connected, R.string.relay_health_checking),
            refused.copy(checking = true).statusLines(),
        )
    }

    /**
     * A relay outside the inbox list never reads as an inbox verdict or check in the list, whatever state MDK gives
     * it, so the row agrees with its page, which says the relay is not in the inbox list.
     */
    @Test fun nonInboxRowShowsNoInboxVerdict() {
        val profileOnly = healthRow(state = RelayHealthStateFfi.HEALTHY, roles = listOf(RelayRoleFfi.WRITE))
        assertEquals(listOf(R.string.relay_health_connected), profileOnly.statusLines())
        assertEquals(listOf(R.string.relay_health_connected), profileOnly.copy(checking = true).statusLines())
        assertEquals(
            listOf(R.string.relay_health_connected),
            profileOnly.copy(state = RelayHealthStateFfi.FAILING).statusLines(),
        )
        assertEquals(listOf(RelayStatusText(R.string.relay_health_delivery_not_inbox)), profileOnly.deliveryLines())
    }

    /** A relay this device refuses says so once: retired always, otherwise only when the address is not flagged. */
    @Test fun refusedRowIsNotDescribedTwice() {
        val retired = healthRow(state = RelayHealthStateFfi.NOT_ALLOWED, fault = RelayHealthFaultFfi.RETIRED)
        val unsafe = healthRow(state = RelayHealthStateFfi.NOT_ALLOWED, fault = RelayHealthFaultFfi.UNSAFE)
        assertEquals(listOf(R.string.relay_health_retired), retired.statusLines(addressNoted = true))
        assertEquals(listOf(R.string.relay_health_not_used), unsafe.statusLines())
        assertEquals(emptyList<Int>(), unsafe.statusLines(addressNoted = true))
    }

    /** A relay that connects and refuses invitations reads as connected, with the refusal, its reason and its time. */
    @Test fun detailsSeparateConnectionFromDelivery() {
        val refused =
            healthRow(
                state = RelayHealthStateFfi.FAILING,
                fault = RelayHealthFaultFfi.PAYMENT_REQUIRED,
                checkedAtUnix = CHECKED_AT,
            )
        assertEquals(listOf(RelayStatusText(R.string.relay_health_connected)), refused.connectionLines())
        assertEquals(
            listOf(
                RelayStatusText(R.string.relay_health_inbox_refused),
                RelayStatusText(R.string.relay_health_fault_payment),
                RelayStatusText(R.string.relay_health_checked_at, checkedAt = CHECKED_AT),
            ),
            refused.deliveryLines(),
        )
    }

    /** An inbox relay no check has decided says so, and an unknown connection says Unknown rather than nothing. */
    @Test fun uncheckedDeliveryAndUnknownConnectionAreNamed() {
        val unknown = healthRow(liveness = RelayStatusFfi.UNKNOWN)
        assertEquals(listOf(RelayStatusText(R.string.relay_health_connection_unknown)), unknown.connectionLines())
        assertEquals(listOf(RelayStatusText(R.string.relay_health_not_checked)), unknown.deliveryLines())
        val profileOnly = healthRow(roles = listOf(RelayRoleFfi.WRITE))
        assertEquals(listOf(RelayStatusText(R.string.relay_health_delivery_not_inbox)), profileOnly.deliveryLines())
    }

    /** A relay this device refuses shows that policy and its reason as its connection, and never delivers here. */
    @Test fun refusedRelayKeepsItsPolicyAndReason() {
        val unsafe = healthRow(state = RelayHealthStateFfi.NOT_ALLOWED, fault = RelayHealthFaultFfi.UNSAFE)
        assertEquals(
            listOf(
                RelayStatusText(R.string.relay_health_not_used),
                RelayStatusText(R.string.relay_health_fault_unsafe),
            ),
            unsafe.connectionLines(),
        )
        assertEquals(listOf(RelayStatusText(R.string.relay_health_delivery_not_allowed)), unsafe.deliveryLines())
        val retired = unsafe.copy(fault = RelayHealthFaultFfi.RETIRED)
        assertEquals(RelayStatusText(R.string.relay_health_retired), retired.connectionLines().first())
    }

    /** While a check runs, what the last one found stays visible and is marked as the previous result. */
    @Test fun recheckMarksThePreviousResult() {
        val rechecking =
            healthRow(
                state = RelayHealthStateFfi.FAILING,
                fault = RelayHealthFaultFfi.PAYMENT_REQUIRED,
                checkedAtUnix = CHECKED_AT,
                checking = true,
            )
        assertEquals(
            listOf(
                RelayStatusText(R.string.relay_health_checking),
                RelayStatusText(R.string.relay_health_inbox_refused, previous = true),
                RelayStatusText(R.string.relay_health_fault_payment, previous = true),
                RelayStatusText(R.string.relay_health_checked_at, previous = true, checkedAt = CHECKED_AT),
            ),
            rechecking.deliveryLines(),
        )
        assertEquals(
            listOf(
                RelayStatusText(R.string.relay_health_checking),
                RelayStatusText(R.string.relay_health_delivery_not_allowed),
            ),
            healthRow(state = RelayHealthStateFfi.NOT_ALLOWED, checking = true).deliveryLines(),
        )
        assertEquals(
            listOf(RelayStatusText(R.string.relay_health_checking)),
            healthRow(checking = true).deliveryLines(),
        )
    }

    /** Removal copy names relays as the rows do, unless another relay shares the name; then the full address. */
    @Test fun removalNamesSpellOutRelaysThatShareAName() {
        val rows = listOf(healthRow(url = "ws://relay.example.com"), healthRow(url = "wss://b.example.com"))
        val health = health(rows = rows)
        assertEquals("b.example.com", relayNames(listOf("wss://b.example.com"), health))
        assertEquals("wss://relay.example.com", relayNames(listOf("wss://relay.example.com"), health))
        assertEquals("relay.example.com", relayNames(listOf("wss://relay.example.com"), null))
    }

    /** A list entry spelled differently from MDK's canonical row URL still finds its row. */
    @Test fun rowsMatchOnTheCanonicalAddress() {
        val health = health(rows = listOf(healthRow(url = "wss://inbox.example.com")))
        assertEquals("wss://inbox.example.com", health.rowFor("WSS://Inbox.Example.com/")?.url)
        assertNull(health.rowFor("wss://other.example.com"))
    }

    /** The check's answer, as MDK then reads it, replaces the shown health, and checking ends with it. */
    @Test fun checkShowsItsAnswer() =
        runTest {
            val answer = health(rows = listOf(healthRow(state = RelayHealthStateFfi.HEALTHY)))
            val state = AccountRelayHealthState(ACCOUNT, read = { answer }, inboxCheck = { answer })
            state.check()
            assertSame(answer, state.health)
            assertFalse(state.checking)
            assertFalse(state.checkFailed)
        }

    /** A check MDK is already running is not a failure; the screen re-reads and waits for its change event. */
    @Test fun checkAlreadyRunningIsNotAFailure() =
        runTest {
            val current = health(rows = listOf(healthRow(checking = true)))
            val state =
                AccountRelayHealthState(
                    ACCOUNT,
                    read = { current },
                    inboxCheck = { throw MarmotKitException.RelayCheckRunning() },
                )
            state.check()
            assertFalse(state.checkFailed)
            assertSame(current, state.health)
            assertTrue(state.checking)
        }

    /** A check asked for while one runs about the old lists starts once that one ends, and only then. */
    @Test fun checkAgainWaitsForARunningCheck() =
        runTest {
            val old = CompletableDeferred<AccountRelayHealthFfi>()
            val answer = health(rows = listOf(healthRow(state = RelayHealthStateFfi.HEALTHY)))
            var checks = 0
            val inboxCheck = suspend { if (checks++ == 0) old.await() else answer }
            val state = AccountRelayHealthState(ACCOUNT, read = { answer }, inboxCheck = inboxCheck)
            val first = launch { state.check() }
            runCurrent()
            val again = launch { state.checkAgain() }
            runCurrent()
            assertEquals(1, checks)
            old.complete(health())
            Snapshot.sendApplyNotifications()
            first.join()
            Snapshot.sendApplyNotifications()
            again.join()
            assertEquals(2, checks)
            assertSame(answer, state.health)
        }

    /** Any other check failure is reported, keeping the health MDK still answers. */
    @Test fun failedCheckIsReported() =
        runTest {
            val state =
                AccountRelayHealthState(ACCOUNT, read = { health() }, inboxCheck = { error("account not active") })
            state.check()
            assertTrue(state.checkFailed)
            assertEquals(health(), state.health)
        }

    /** Only this account's relay-health event re-reads. */
    @Test fun onlyThisAccountsEventReReads() =
        runTest {
            var reads = 0
            val read = { health().also { reads++ } }
            val state = AccountRelayHealthState(ACCOUNT, read = read, inboxCheck = { health() })
            state.onEvent(MarmotEventFfi.RelayHealthChanged(accountIdHex = "aa", accountLabel = "other"))
            assertEquals(0, reads)
            state.onEvent(MarmotEventFfi.RelayHealthChanged(accountIdHex = "aa", accountLabel = ACCOUNT))
            assertEquals(1, reads)
        }

    /** The stream's opening and each later snapshot re-read health, so connection changes show while Relays is open. */
    @Test fun livenessSnapshotsReReadUntilTheStreamEnds() =
        runTest {
            val statuses = ArrayDeque(listOf(RelayStatusFfi.OFFLINE, RelayStatusFfi.OFFLINE, RelayStatusFfi.CONNECTED))
            val read = { health(rows = listOf(healthRow(liveness = statuses.removeFirst()))) }
            val state = AccountRelayHealthState(ACCOUNT, read = read, inboxCheck = { health() })
            val snapshots = ArrayDeque(listOf(livenessSnapshot(), livenessSnapshot()))
            state.followLiveness { snapshots.removeFirstOrNull() }
            assertEquals(
                RelayStatusFfi.CONNECTED,
                state.health
                    ?.rows
                    ?.single()
                    ?.liveness,
            )
            assertTrue(statuses.isEmpty())
        }

    /** A stream whose opening snapshot is the only one still re-reads, so a relay that connected meanwhile shows. */
    @Test fun openingSnapshotAloneReReads() =
        runTest {
            val connected = health(rows = listOf(healthRow(liveness = RelayStatusFfi.CONNECTED)))
            val state = AccountRelayHealthState(ACCOUNT, read = { connected }, inboxCheck = { health() })
            state.followLiveness { null }
            assertSame(connected, state.health)
        }

    /** A read that resumes after a check answered keeps the check's answer rather than its older one. */
    @Test fun slowReadDoesNotReplaceANewerCheckAnswer() =
        runTest {
            val stale = CompletableDeferred<AccountRelayHealthFfi>()
            val answer = health(rows = listOf(healthRow(state = RelayHealthStateFfi.HEALTHY)))
            var reads = 0
            val read = suspend { if (reads++ == 0) stale.await() else answer }
            val state = AccountRelayHealthState(ACCOUNT, read = read, inboxCheck = { answer })
            val reading = launch { state.refresh() }
            runCurrent()
            state.check()
            stale.complete(health(rows = listOf(healthRow(state = RelayHealthStateFfi.FAILING))))
            reading.join()
            assertSame(answer, state.health)
        }

    /** A relay that connects while a check runs shows connected, though the check answered before the dropped read. */
    @Test fun connectionSeenDuringACheckOutlivesTheCheckAnswer() =
        runTest {
            val connected = health(rows = listOf(healthRow(liveness = RelayStatusFfi.CONNECTED)))
            val inFlight = CompletableDeferred<AccountRelayHealthFfi>()
            var reads = 0
            val read = suspend { if (reads++ == 0) inFlight.await() else connected }
            val offlineAnswer = health(rows = listOf(healthRow(liveness = RelayStatusFfi.OFFLINE)))
            val state = AccountRelayHealthState(ACCOUNT, read = read, inboxCheck = { offlineAnswer })
            val reading = launch { state.refresh() }
            runCurrent()
            state.check()
            inFlight.complete(connected)
            reading.join()
            assertEquals(
                RelayStatusFfi.CONNECTED,
                state.health
                    ?.rows
                    ?.single()
                    ?.liveness,
            )
        }

    /** A check Relays did not start re-reads until MDK stops reporting it, since a same-verdict end sends no event. */
    @Test fun backgroundCheckSettlesWithoutAnEvent() =
        runTest {
            val answers = ArrayDeque(listOf(true, true, false).map { health(rows = listOf(healthRow(checking = it))) })
            val state = AccountRelayHealthState(ACCOUNT, read = { answers.removeFirst() }, inboxCheck = { health() })
            state.refresh()
            assertTrue(state.backgroundChecking)
            state.settleBackgroundCheck(pollMs = 1_000)
            assertFalse(state.checking)
            assertEquals(2_000L, currentTime)
        }

    /** Health starts unsettled, stays unsettled if cancelled, and settles on either a successful or failed read. */
    @Test fun initialReadSettledTracksSuccessFailureAndCancellation() =
        runTest {
            val blocked = CompletableDeferred<AccountRelayHealthFfi>()
            val cancelled = AccountRelayHealthState(ACCOUNT, read = { blocked.await() }, inboxCheck = { health() })
            assertFalse(cancelled.settled)
            val job = launch { cancelled.refresh() }
            runCurrent()
            job.cancel()
            job.join()
            assertFalse(cancelled.settled)

            val failed = AccountRelayHealthState(ACCOUNT, read = { error("offline") }, inboxCheck = { health() })
            assertFalse(failed.settled)
            failed.refresh()
            assertTrue(failed.settled)

            val ok = AccountRelayHealthState(ACCOUNT, read = { health() }, inboxCheck = { health() })
            assertFalse(ok.settled)
            ok.refresh()
            assertTrue(ok.settled)
        }

    /** A superseded read that finishes while a newer read is still in flight does not mark health settled early. */
    @Test fun supersededReadFinishingFirstDoesNotSettleHealthEarly() =
        runTest {
            val first = CompletableDeferred<AccountRelayHealthFfi>()
            val second = CompletableDeferred<AccountRelayHealthFfi>()
            var calls = 0
            val read = suspend { if (calls++ == 0) first.await() else second.await() }
            val state = AccountRelayHealthState(ACCOUNT, read = read, inboxCheck = { health() })
            val job1 = launch { state.refresh(forceNew = false) }
            runCurrent()
            val job2 = launch { state.refresh(forceNew = true) }
            runCurrent()
            assertFalse(state.settled)

            first.complete(health())
            job1.join()
            assertEquals(null, state.health)
            assertFalse(state.settled)

            val fresh = health(rows = listOf(healthRow(state = RelayHealthStateFfi.HEALTHY)))
            second.complete(fresh)
            job2.join()
            assertSame(fresh, state.health)
            assertTrue(state.settled)
        }

    private companion object {
        const val ACCOUNT = "account"
        const val CHECKED_AT = 1_764_500_000uL
    }
}

/** One relay-health row, connected and unchecked unless told otherwise. */
internal fun healthRow(
    url: String = "wss://relay.example.com",
    state: RelayHealthStateFfi = RelayHealthStateFfi.UNCHECKED,
    fault: RelayHealthFaultFfi? = null,
    liveness: RelayStatusFfi = RelayStatusFfi.CONNECTED,
    checkedAtUnix: ULong? = null,
    checking: Boolean = false,
    roles: List<RelayRoleFfi> = listOf(RelayRoleFfi.INBOX),
): RelayHealthRowFfi =
    RelayHealthRowFfi(
        url = url,
        roles = roles,
        state = state,
        fault = fault,
        liveness = liveness,
        checkedAtUnix = checkedAtUnix,
        checking = checking,
        lastHealthyUnix = null,
        unhealthySinceUnix = null,
        consecutiveFailures = 0u,
        capabilities = UNKNOWN_CAPABILITIES,
    )

/** No NIP-11 document fetched yet, so MDK knows no limit or restriction for the relay. */
private val UNKNOWN_CAPABILITIES =
    RelayCapabilitiesSummaryFfi(
        nip11Status = RelayNip11StatusFfi.UNKNOWN,
        effectiveMaxEventBytes = null,
        maxContentLength = null,
        minPowDifficulty = null,
        authRequired = false,
        paymentRequired = false,
        restrictedWrites = false,
        supportsNegentropy = false,
        name = null,
        software = null,
        version = null,
    )

/** One inbox warning with the given repairs. */
internal fun warning(
    kind: RelayWarningKindFfi = RelayWarningKindFfi.INBOX_RELAY_FAILING,
    severity: RelayWarningSeverityFfi = RelayWarningSeverityFfi.WARNING,
    relays: List<String> = emptyList(),
    actions: List<RelayRepairActionFfi> = emptyList(),
): AccountRelayWarningFfi =
    AccountRelayWarningFfi(
        kind = kind,
        severity = severity,
        relays = relays,
        actions = actions,
        observedValue = null,
        recommendedValue = null,
        dismissed = false,
        affectedRelaysFingerprint = "${kind.name}:${relays.joinToString(",")}",
        dismissedUntilUnix = null,
    )

/** MDK's relay health for a published inbox list. */
internal fun health(
    rows: List<RelayHealthRowFfi> = emptyList(),
    warnings: List<AccountRelayWarningFfi> = emptyList(),
): AccountRelayHealthFfi =
    AccountRelayHealthFfi(
        inboxList = RelayListPresenceFfi.PUBLISHED,
        rows = rows,
        warnings = warnings,
        highestSeverity = warnings.firstOrNull()?.severity,
        fallsBackToDefaults = false,
        activeHighestSeverity = warnings.firstOrNull()?.severity,
    )

/** One relay's liveness entry, as a snapshot from MDK's liveness stream carries it. */
internal fun livenessSnapshot(): List<RelayLivenessFfi> {
    val relay = RelayLivenessFfi("wss://relay.example.com", RelayStatusFfi.CONNECTED, null, null)
    return listOf(relay)
}
