package dev.ipf.whitenoise.android.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayRepairApplyOutcomeFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Fix setup on Relays from the warning to the lists read back, with a MarmotKit fake that holds the publication. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class RelayRepairScreenTest {
    @get:Rule val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val applied = mutableListOf<Pair<String, RelayRepairProposalFfi>>()
    private var proposed = 0
    private var publication: Continuation<RelayRepairApplyOutcomeFfi>? = null
    private var inbox = listOf(KEPT, BROKEN)
    private var health = BROKEN_HEALTH
    private var proposal = PROPOSAL
    private var posting = listOf(KEPT)
    private var checks = 0

    /** Every relay in the preview names its lists, every change also its reason, and closing it publishes nothing. */
    @Test fun previewExplainsEveryChangeAndClosingPublishesNothing() {
        openPreview()
        val broken = row("remove.$BROKEN")
        assertTrue(broken, app.getString(R.string.relay_role_inbox) in broken)
        assertTrue(broken, app.getString(R.string.profile) in broken)
        assertTrue(broken, "Where I post" !in broken)
        assertTrue(broken, app.getString(R.string.relay_health_fault_retired) in broken)
        val new = row("add.$NEW")
        assertTrue(new, app.getString(R.string.relay_repair_reason_redundancy) in new)
        val kept = row("keep.$KEPT")
        assertTrue(kept, app.getString(R.string.relay_role_inbox) in kept)
        compose.onNodeWithContentDescription(app.getString(R.string.close)).performClick()
        awaitCondition { !shown(PREVIEW) }
        assertEquals(emptyList<Any>(), applied)
    }

    /** A relay whose profile roles are split between two groups names the role each group is about. */
    @Test fun splitPostingRolesAreNamed() {
        proposal =
            PROPOSAL.copy(
                adding = listOf(repairEntry(KEPT, RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY, WRITE_ONLY)),
                retaining = listOf(repairEntry(KEPT, roles = listOf(RelayRoleFfi.INBOX, RelayRoleFfi.READ))),
            )
        openPreview()
        val list = app.getString(R.string.profile)
        val added = row("add.$KEPT")
        assertTrue(added, "$list (${app.getString(R.string.setup_review_role_write)})" in added)
        val kept = row("keep.$KEPT")
        assertTrue(kept, "$list (${app.getString(R.string.setup_review_role_read)})" in kept)
        val broken = row("remove.$BROKEN")
        assertTrue(broken, list in broken && "$list (" !in broken)
    }

    /**
     * Confirming publishes the previewed proposal once; the matching lists then close the sheet and the warning, and
     * one check gives the relay it added a status.
     */
    @Test fun confirmedRepairClearsTheWarning() {
        val appState = openPreview()
        confirm()
        assertEquals(listOf(ACCOUNT_REF to PROPOSAL), applied)
        assertTrue(shown(PREVIEW))
        inbox = listOf(KEPT, NEW)
        health = health()
        answer(repairOutcome(inbox = true, nip65 = true))
        awaitCondition { !shown(PREVIEW) && !shown(WARNING) && !shown(RELAY_REPAIR_TAG) && shown("relays.row.$NEW") }
        awaitCondition { checks > 0 }
        compose.waitForIdle()
        assertEquals(1, checks)
        assertEquals(AppText.Resource(R.string.toast_relay_list_updated), appState.transientNotice?.title)
        assertEquals(1, applied.size)
    }

    /** A list left unpublished keeps the sheet open, says which one, and shows the lists as they are now. */
    @Test fun partialPublicationStaysOpen() {
        val appState = openPreview()
        confirm()
        proposal = PROPOSAL.copy(proposalId = "rest")
        answer(repairOutcome(nip65 = true, inboxError = "no relay accepted it"))
        awaitCondition { shown("relay.repair.notice.InboxNotPublished") }
        assertTrue(shown(WARNING))
        assertNull(appState.toast)
        assertNull(appState.transientNotice)
        confirm(attempts = 2)
        assertEquals("rest", applied.last().second.proposalId)
        assertEquals(0, checks)
    }

    /** Taps that land after a stale answer publish nothing: the new changes are opened first, then confirmed. */
    @Test fun tapAfterAStaleAnswerPublishesNothing() {
        openPreview()
        confirm()
        proposal = PROPOSAL.copy(proposalId = "newer", adding = listOf(repairEntry(OTHER, PROPOSAL.adding[0].reason)))
        fail(MarmotKitException.StaleRelayRepairProposal())
        awaitCondition { shown("relay.repair.notice.Stale") }
        repeat(2) { compose.onNodeWithTag("relay.repair.confirm").performClick() }
        compose.waitForIdle()
        assertEquals(1, applied.size)
        assertTrue(!shown("relay.repair.add.$OTHER"))
        compose.onNodeWithTag("relay.repair.review").performClick()
        awaitCondition { shown("relay.repair.add.$OTHER") && !shown("relay.repair.review") }
        confirm(attempts = 2)
        assertEquals("newer", applied.last().second.proposalId)
    }

    /** A signer that never answered is named in the open sheet, whose report can be copied, and a retry is offered. */
    @Test fun unansweredSignerIsNamedAndCopyable() {
        openPreview()
        confirm()
        fail(MarmotKitException.ExternalSignerUnanswered(ACCOUNT_REF))
        assertFailureShown(R.string.remote_signer_error_timeout, "ExternalSignerUnanswered")
        confirm(attempts = 2)
    }

    /** An unlinked account says so with its report, and the button closes the sheet instead of trying again. */
    @Test fun unlinkedAccountIsNamedAndNotRetried() {
        openPreview()
        confirm()
        fail(MarmotKitException.AccountUnlinked(ACCOUNT_REF))
        assertFailureShown(R.string.error_account_unlinked, "AccountUnlinked")
        compose.onNodeWithTag("relay.repair.confirm").performClick()
        awaitCondition { !shown(PREVIEW) }
        assertEquals(1, applied.size)
    }

    /** With the sheet closed, the usual failure message carries the same text and report. */
    @Test fun failureAfterClosingNamesItsCause() {
        val appState = openPreview()
        confirm()
        compose.onNodeWithContentDescription(app.getString(R.string.close)).performClick()
        awaitCondition { !shown(PREVIEW) }
        fail(MarmotKitException.AccountUnlinked(ACCOUNT_REF))
        awaitCondition { appState.toast != null }
        assertEquals(AppText.Resource(R.string.error_account_unlinked), appState.toast?.detail)
        val report = appState.toast?.diagnosticReport.orEmpty()
        assertTrue(report, RELAY_REPAIR_OPERATION in report && ACCOUNT_REF !in report)
    }

    /** After a switch the first account's publication ends quietly, and its preview is gone. */
    @Test fun accountSwitchDuringThePublicationShowsNothing() {
        val appState = openPreview()
        confirm()
        compose.runOnIdle { appState.switchTo(OTHER_REF) }
        awaitCondition { !shown(PREVIEW) }
        answer(repairOutcome(inbox = true, nip65 = true))
        awaitCondition { !appState.relayOperationState(ACCOUNT_REF).busy }
        assertEquals(listOf(ACCOUNT_REF), applied.map { it.first })
        assertEquals(0, checks)
        assertNull(appState.toast)
        assertNull(appState.transientNotice)
    }

    /** Relays without a warning are not measured against MDK's repair, whatever it would propose. */
    @Test fun relaysWithoutAWarningOfferNoRepair() {
        health = health(rows = listOf(healthRow(url = BROKEN)))
        show()
        awaitCondition { shown("relays.row.$BROKEN") }
        assertEquals(0, proposed)
        assertTrue(!shown(RELAY_REPAIR_TAG))
    }

    /** A new account keeps its five default posting relays: a small size limit says why there is no Fix setup. */
    @Test fun newAccountIsNotOfferedToDropDefaultRelays() {
        inbox = MarmotClient.bootstrapRelays
        posting = MarmotClient.accountRelays
        assertEquals(5, posting.size)
        val small = MarmotClient.generalPurposeRelays - "wss://relay.primal.net"
        health =
            health(
                rows = inbox.map { healthRow(url = it) },
                warnings = listOf(warning(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, relays = small)),
            )
        proposal = sizeLimitRepair(RelayRepairScopeFfi.ALL, dropped = small)
        show()
        awaitCondition { shown("relay-warning.RELAY_EVENT_LIMIT_TOO_SMALL.WARNING") && proposed >= 3 }
        compose.waitForIdle()
        assertTrue(!shown(RELAY_REPAIR_TAG) && !shown(RELAY_REPAIR_MANUAL_TAG))
        assertTrue(shown(RELAY_REPAIR_HELD_BACK_TAG))
    }

    /** A repair MDK leaves to the person shows that text, without a button. */
    @Test fun manualReviewShowsNoButton() {
        proposal = repairProposal(mode = RelayRepairModeFfi.MANUAL_REVIEW)
        show()
        awaitCondition { shown(RELAY_REPAIR_MANUAL_TAG) }
        assertTrue(!shown(RELAY_REPAIR_TAG))
    }

    /** Shows Relays and opens the preview from its one Fix setup action. */
    private fun openPreview(): WhiteNoiseAppState {
        val appState = show()
        awaitCondition { shown(WARNING) && shown(RELAY_REPAIR_TAG) }
        compose.onNodeWithTag(RELAY_REPAIR_TAG).performScrollTo().performClick()
        awaitCondition { shown(PREVIEW) }
        return appState
    }

    /** Taps the preview's one confirmation and waits for the native call it makes. */
    private fun confirm(attempts: Int = 1) {
        compose.waitForIdle()
        compose.onNodeWithTag("relay.repair.confirm").performClick()
        awaitCondition { applied.size == attempts }
    }

    /** Answers the held publication. */
    private fun answer(outcome: RelayRepairApplyOutcomeFfi) = end(Result.success(outcome))

    /** Ends the held publication with [error]. */
    private fun fail(error: MarmotKitException) = end(Result.failure(error))

    private fun end(result: Result<RelayRepairApplyOutcomeFfi>) =
        compose.runOnIdle {
            val held = checkNotNull(publication)
            publication = null
            held.resumeWith(result)
        }

    /** The open sheet explains a failure with [detail], and Copy puts its report, naming [error], on the clipboard. */
    private fun assertFailureShown(
        @StringRes detail: Int,
        error: String,
    ) {
        awaitCondition { shown("relay.repair.notice.Failed") }
        compose.onNodeWithText(app.getString(detail)).assertExists()
        compose.onNodeWithContentDescription(app.getString(R.string.copy)).performClick()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        awaitCondition { clipboard.primaryClip != null }
        val report = checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
        assertTrue(report, RELAY_REPAIR_OPERATION in report && error in report && ACCOUNT_REF !in report)
    }

    /** Everything the preview row tagged [tag] says. */
    private fun row(tag: String): String {
        val config = compose.onNodeWithTag("relay.repair.$tag").fetchSemanticsNode().config
        return config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Shows the Relays list of a signed-in account whose MarmotKit calls go to [native]. */
    private fun show(): WhiteNoiseAppState {
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { ref -> if (ref == OTHER_REF) OTHER_ID else ACCOUNT_ID },
                accounts =
                    listOf(
                        UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID),
                        UiOtherFixtures.account(OTHER_REF, OTHER_ID),
                    ),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime("relay-repair-test", native()),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        compose.setContent { WhiteNoiseTheme(darkTheme = false) { RelaysScreen(appState = appState, onBack = {}) } }
        return appState
    }

    /** Makes [account] the attached account through a finished switch request. */
    private fun WhiteNoiseAppState.switchTo(account: String) {
        val handoff = accountSession.handoff
        val request = handoff.beginRequest(account)
        switchMediaSessionForTest(account)
        handoff.finishRequest(request)
    }

    /** A MarmotKit fake with this test's lists, health and proposal, which holds each publication for [answer]. */
    private fun native(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name) {
                "accountRelayLists" -> relayLists(nip65 = posting, inbox = inbox)
                "accountNip65Relays" -> posting
                "accountRelayHealth" -> if (args[0] == ACCOUNT_REF) health else health()
                "checkAccountRelays" -> health.also { checks++ }
                "proposeRelayRepair" -> proposal.also { proposed++ }
                "applyRelayRepair" -> {
                    applied += args[0] as String to args[1] as RelayRepairProposalFfi
                    @Suppress("UNCHECKED_CAST")
                    publication = args.last() as Continuation<RelayRepairApplyOutcomeFfi>
                    COROUTINE_SUSPENDED
                }
                "toString" -> "RelayRepairFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> error("unexpected native call ${method.name}")
            }
        } as MarmotInterface

    /** Waits for [condition], idling the main looper so work posted back from the mutation scope can finish. */
    private fun awaitCondition(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MILLIS) {
            ShadowLooper.idleMainLooper()
            condition()
        }

    private companion object {
        const val ACCOUNT_REF = "relay-repair-account"
        const val OTHER_REF = "relay-repair-other"
        val ACCOUNT_ID = "a1".repeat(32)
        val OTHER_ID = "b2".repeat(32)
        const val KEPT = "wss://kept.example.com"
        const val BROKEN = "wss://broken.example.com"
        const val NEW = "wss://new.example.com"
        const val OTHER = "wss://other.example.com"
        val WRITE_ONLY = listOf(RelayRoleFfi.WRITE)
        const val WARNING = "relay-warning.INBOX_RELAY_FAILING"
        const val PREVIEW = "relay.repair.preview"
        const val WAIT_MILLIS = 5_000L
        val BROKEN_HEALTH: AccountRelayHealthFfi =
            health(
                rows = listOf(healthRow(url = KEPT), healthRow(url = BROKEN)),
                warnings = listOf(warning(relays = listOf(BROKEN))),
            )
        val PROPOSAL =
            repairProposal(
                adding = listOf(repairEntry(NEW, RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY)),
                removing =
                    listOf(
                        repairEntry(
                            BROKEN,
                            RelayRepairReasonFfi.RETIRED,
                            listOf(RelayRoleFfi.INBOX, RelayRoleFfi.READ, RelayRoleFfi.WRITE),
                        ),
                    ),
                retaining = listOf(repairEntry(KEPT, roles = listOf(RelayRoleFfi.INBOX, RelayRoleFfi.WRITE))),
            )
    }
}
