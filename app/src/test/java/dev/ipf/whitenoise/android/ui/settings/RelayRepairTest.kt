package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayRepairApplyOutcomeFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The repair preview's rules: what it offers, what a confirmation publishes and what each result leaves open. */
class RelayRepairTest {
    private val applied = mutableListOf<RelayRepairProposalFfi>()
    private val edits = mutableListOf<RelayListChange>()
    private var proposals: (RelayRepairScopeFfi) -> RelayRepairProposalFfi = { BOTH_LISTS }
    private var outcome: () -> RelayRepairApplyOutcomeFfi = { repairOutcome(inbox = true, nip65 = true) }
    private var published = mapOf(RelayListKind.Inbox to listOf(KEPT, NEW), RelayListKind.Nip65 to listOf(KEPT))
    private val repair =
        RelayRepairState(
            propose = { scope -> proposals(scope) },
            apply = { proposal ->
                applied += proposal
                outcome()
            },
            published = { kind -> published.getValue(kind) },
            recordEdit = { edits += it },
        )

    /** Without an active warning MDK is not asked, and a proposal it can't apply or fails to make opens nothing. */
    @Test fun onlyAnApplicableProposalForAWarningOpens() =
        runTest {
            var asked = 0
            proposals = { BOTH_LISTS.also { asked++ } }
            repair.plan(warned = false)
            repair.open()
            assertEquals(0, asked)
            assertNull(repair.proposal)
            assertNull(repair.preview)
            proposals = { error("MDK can't make a proposal") }
            repair.plan(warned = true)
            repair.open()
            assertNull(repair.proposal)
            assertNull(repair.preview)
            listOf(RelayRepairModeFfi.NO_CHANGES, RelayRepairModeFfi.MANUAL_REVIEW).forEach { mode ->
                proposals = { repairProposal(mode = mode) }
                repair.plan(warned = true)
                repair.open()
                assertEquals(mode, repair.proposal?.mode)
                assertNull(repair.preview)
            }
        }

    /** Opening, closing and planning again publish nothing, and an open preview keeps what the person is reading. */
    @Test fun previewKeepsItsProposalUntilConfirmed() =
        runTest {
            openPreview()
            proposals = { NEWER }
            repair.plan(warned = true)
            assertEquals(RelayRepairPreview(BOTH_LISTS), repair.preview)
            repair.close()
            assertNull(repair.preview)
            assertEquals(emptyList<RelayRepairProposalFfi>(), applied)
        }

    /** A confirmation applies exactly the previewed proposal, and matching lists afterwards finish it. */
    @Test fun confirmedRepairReadsBackAsPreviewed() =
        runTest {
            openPreview()
            published = mapOf(RelayListKind.Inbox to listOf("$NEW/", KEPT), RelayListKind.Nip65 to listOf(KEPT))
            assertNull(repair.confirm(BOTH_LISTS))
            assertEquals(listOf(BOTH_LISTS), applied)
            assertEquals(
                listOf(
                    RelayListChange(RelayListKind.Inbox, setOf(NEW), setOf(BROKEN)),
                    RelayListChange(RelayListKind.Nip65, emptySet(), setOf(BROKEN)),
                ),
                edits,
            )
        }

    /** A stale confirmation shows the new proposal and publishes it only after another confirmation. */
    @Test fun staleProposalNeedsANewConfirmation() =
        runTest {
            openPreview()
            proposals = { NEWER }
            outcome = { throw MarmotKitException.StaleRelayRepairProposal() }
            assertEquals(STALE, repair.confirm(BOTH_LISTS))
            assertEquals(RelayRepairPreview(NEWER, STALE, unread = true), repair.preview)
            assertEquals(listOf(BOTH_LISTS), applied)
            assertEquals(emptyList<RelayListChange>(), edits)
        }

    /** One published list is recorded, the other is named, and the preview then offers what is still open. */
    @Test fun partialPublicationNamesTheListLeftOut() =
        runTest {
            openPreview()
            proposals = { NEWER }
            outcome = { repairOutcome(nip65 = true, inboxError = "no relay accepted it") }
            published = mapOf(RelayListKind.Inbox to listOf(KEPT, BROKEN), RelayListKind.Nip65 to listOf(KEPT))
            val inboxLeft = RelayRepairProblem(RelayRepairNotice.InboxNotPublished)
            assertEquals(inboxLeft, repair.confirm(BOTH_LISTS))
            assertEquals(RelayRepairPreview(NEWER, inboxLeft), repair.preview)
            assertEquals(listOf(RelayListKind.Nip65), edits.map { it.kind })
            outcome = { repairOutcome(inbox = true, nip65Error = "no relay accepted it") }
            published = mapOf(RelayListKind.Inbox to listOf(KEPT, NEW), RelayListKind.Nip65 to listOf(KEPT, BROKEN))
            assertEquals(RelayRepairNotice.PostingNotPublished, repair.confirm(BOTH_LISTS)?.notice)
        }

    /** The one list relays accepted is not called updated when it reads back differently. */
    @Test fun partialPublicationWithADifferentListIsNotCalledUpdated() =
        runTest {
            assertPartialUnconfirmed { kind -> mapOf(kind to listOf(KEPT, BROKEN)) }
        }

    /** Nor when it can't be read back, in which case the attempt still ends and can be retried. */
    @Test fun partialPublicationThatCannotBeReadIsNotCalledUpdated() =
        runTest {
            assertPartialUnconfirmed { emptyMap() }
        }

    /** A refused signature or no answer keeps the proposal open for another try and records no edit. */
    @Test fun failedRepairCanBeRetried() =
        runTest {
            openPreview()
            val refused = IllegalStateException("signer refused")
            outcome = { throw refused }
            val failed = RelayRepairProblem(RelayRepairNotice.Failed, refused)
            assertEquals(failed, repair.confirm(BOTH_LISTS))
            assertEquals(RelayRepairPreview(BOTH_LISTS, failed), repair.preview)
            assertEquals(emptyList<RelayListChange>(), edits)
        }

    /** A removal or addition the confirmed preview didn't show waits to be read, whatever ended the attempt. */
    @Test fun changesTheConfirmedPreviewDidNotShowAreUnread() =
        runTest {
            openPreview()
            outcome = { error("signer refused") }
            listOf(
                BOTH_LISTS.copy(removing = BOTH_LISTS.removing + repairEntry(KEPT, RelayRepairReasonFfi.FAILING)),
                BOTH_LISTS.copy(adding = BOTH_LISTS.adding.map { it.copy(roles = EVERY_ROLE) }),
            ).forEach { changed ->
                proposals = { changed }
                repair.confirm(BOTH_LISTS)
                assertEquals(changed, repair.preview?.proposal)
                assertEquals(true, repair.preview?.unread)
            }
        }

    /** An account this device was unlinked from can't publish, so trying again is not offered. */
    @Test fun unlinkedAccountGetsNoNewProposal() =
        runTest {
            openPreview()
            val unlinked = MarmotKitException.AccountUnlinked("account")
            outcome = { throw unlinked }
            val failed = RelayRepairProblem(RelayRepairNotice.Failed, unlinked)
            assertEquals(failed, repair.confirm(BOTH_LISTS))
            assertEquals(RelayRepairPreview(null, failed), repair.preview)
        }

    /** Relays accepting the lists is not enough: lists that read back differently are not called fixed. */
    @Test fun differentListsAfterwardsAreReported() =
        runTest {
            openPreview()
            published = mapOf(RelayListKind.Inbox to listOf(KEPT, BROKEN), RelayListKind.Nip65 to listOf(KEPT))
            assertEquals(RelayRepairNotice.Unconfirmed, repair.confirm(BOTH_LISTS)?.notice)
            published = emptyMap()
            assertEquals(RelayRepairNotice.Unconfirmed, repair.confirm(BOTH_LISTS)?.notice)
        }

    /** A problem after the person closed the sheet does not open it again. */
    @Test fun closedPreviewStaysClosed() =
        runTest {
            openPreview()
            outcome = {
                repair.close()
                error("signer refused")
            }
            assertEquals(RelayRepairNotice.Failed, repair.confirm(BOTH_LISTS)?.notice)
            assertNull(repair.preview)
        }

    /** When both lists together need a manual review, MDK is asked for each list, and an applicable one is offered. */
    @Test fun oneListIsRepairedWhenTheOtherNeedsReview() =
        runTest {
            val asked = mutableListOf<RelayRepairScopeFfi>()
            proposals = { scope ->
                asked += scope
                val applicable = scope == RelayRepairScopeFfi.NIP65_ONLY
                val mode = if (applicable) RelayRepairModeFfi.APPLICABLE else RelayRepairModeFfi.MANUAL_REVIEW
                repairProposal(id = scope.name, mode = mode, scope = scope)
            }
            openPreview()
            assertEquals(RelayRepairScopeFfi.entries, asked)
            assertEquals(RelayRepairScopeFfi.NIP65_ONLY, repair.preview?.proposal?.scope)
        }

    /** A new account's default posting relays are not offered for removal over their size limit, in any scope. */
    @Test fun sizeLimitAloneNeverCostsPostingRelays() =
        runTest {
            val asked = mutableListOf<RelayRepairScopeFfi>()
            proposals = { scope ->
                asked += scope
                if (scope == RelayRepairScopeFfi.INBOX_ONLY) {
                    repairProposal(mode = RelayRepairModeFfi.NO_CHANGES, scope = scope)
                } else {
                    sizeLimitRepair(scope, dropped = SMALL_DEFAULTS)
                }
            }
            openPreview()
            assertEquals(RelayRepairScopeFfi.entries, asked)
            assertNull(repair.proposal)
            assertNull(repair.preview)
            assertTrue(repair.heldBack)
            proposals = { error("MDK can't make a proposal") }
            repair.plan(warned = true)
            assertFalse(repair.heldBack)
        }

    /**
     * A real inbox fault beside the size limit still gets its repair, for the inbox alone. The wider proposal names one
     * reason per relay, so the failing relay, which is in both lists, hides that posting loses it for its size. The
     * wider proposal is never published, not even when the first confirmation was stale.
     */
    @Test fun inboxFaultBesideTheSizeLimitIsRepairedAlone() =
        runTest {
            val wide =
                repairProposal(
                    id = "wide",
                    removing = listOf(repairEntry(BROKEN, RelayRepairReasonFfi.FAILING, EVERY_ROLE)),
                    retaining = listOf(repairEntry(KEPT, roles = EVERY_ROLE)),
                    nip65Changes = listOf(postingRemoval(BROKEN, RelayRepairReasonFfi.EVENT_LIMIT_TOO_SMALL)),
                )
            val inboxOnly =
                repairProposal(
                    id = "inbox",
                    scope = RelayRepairScopeFfi.INBOX_ONLY,
                    removing = listOf(repairEntry(BROKEN, RelayRepairReasonFfi.FAILING)),
                    retaining = listOf(repairEntry(KEPT)),
                )
            proposals = { scope -> if (scope == RelayRepairScopeFfi.INBOX_ONLY) inboxOnly else wide }
            openPreview()
            assertEquals(RelayRepairPreview(inboxOnly), repair.preview)
            outcome = { throw MarmotKitException.StaleRelayRepairProposal() }
            assertEquals(STALE, repair.confirm(inboxOnly))
            assertEquals(RelayRepairPreview(inboxOnly, STALE, unread = true), repair.preview)
            outcome = { repairOutcome(inbox = true) }
            published = mapOf(RelayListKind.Inbox to listOf(KEPT), RelayListKind.Nip65 to listOf(KEPT, BROKEN))
            assertNull(repair.confirm(inboxOnly))
            assertEquals(listOf(inboxOnly, inboxOnly), applied)
            assertEquals(listOf(RelayListChange(RelayListKind.Inbox, emptySet(), setOf(BROKEN))), edits)
        }

    /** Another fault still takes a relay out of Profile relays: only the size limit is held back. */
    @Test fun postingRelayWithAnotherFaultIsStillOffered() =
        runTest {
            val retired = BOTH_LISTS.copy(nip65Changes = listOf(postingRemoval(BROKEN, RelayRepairReasonFfi.RETIRED)))
            proposals = { retired }
            openPreview()
            assertEquals(RelayRepairPreview(retired), repair.preview)
        }

    /** Publishes only the inbox, then only Profile relays, with [readBack] giving the lists readable after each. */
    private suspend fun assertPartialUnconfirmed(readBack: (RelayListKind) -> Map<RelayListKind, List<String>>) {
        openPreview()
        mapOf(
            RelayListKind.Inbox to repairOutcome(inbox = true, nip65Error = "no relay accepted it"),
            RelayListKind.Nip65 to repairOutcome(nip65 = true, inboxError = "no relay accepted it"),
        ).forEach { (kind, result) ->
            outcome = { result }
            published = readBack(kind)
            val unconfirmed = RelayRepairProblem(RelayRepairNotice.Unconfirmed)
            assertEquals(kind.name, unconfirmed, repair.confirm(BOTH_LISTS))
            assertEquals(RelayRepairPreview(BOTH_LISTS, unconfirmed), repair.preview)
        }
        assertEquals(RelayListKind.entries.toSet(), edits.map { it.kind }.toSet())
    }

    /** Plans for an active warning and opens the preview. */
    private suspend fun openPreview() {
        repair.plan(warned = true)
        repair.open()
    }

    private companion object {
        const val KEPT = "wss://kept.example.com"
        const val BROKEN = "wss://broken.example.com"
        const val NEW = "wss://new.example.com"
        val SMALL_DEFAULTS = MarmotClient.generalPurposeRelays - "wss://relay.primal.net"
        val EVERY_ROLE = listOf(RelayRoleFfi.INBOX, RelayRoleFfi.READ, RelayRoleFfi.WRITE)
        val BOTH_LISTS =
            repairProposal(
                adding = listOf(repairEntry(NEW, RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY)),
                removing = listOf(repairEntry(BROKEN, RelayRepairReasonFfi.RETIRED, EVERY_ROLE)),
                retaining = listOf(repairEntry(KEPT, roles = EVERY_ROLE)),
            )
        val STALE = RelayRepairProblem(RelayRepairNotice.Stale)
        val NEWER = BOTH_LISTS.copy(proposalId = "newer", adding = emptyList())
    }
}
