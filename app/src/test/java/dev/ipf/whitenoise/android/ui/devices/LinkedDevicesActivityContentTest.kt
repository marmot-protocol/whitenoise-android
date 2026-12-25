package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DeviceLinkAttemptFfi
import dev.ipf.marmotkit.DeviceLinkAttemptStateFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkAttemptHistory
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.deviceLinkActivityView
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Incoming activity stays passive, accessible and live beside the existing missed-request notices. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class LinkedDevicesActivityContentTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Neither an unavailable read nor an empty read emits a section heading or placeholder. */
    @Test fun nullAndEmptyActivityAreHidden() {
        val attempts = mutableStateOf<List<DeviceLinkAttemptFfi>?>(null)
        content { LinkedDevicesHealth(linkActivity = deviceLinkActivityView(attempts.value, emptyList())) }
        assertActivityHidden()
        compose.runOnIdle { attempts.value = emptyList() }
        assertActivityHidden()
    }

    /** A mounted screen follows refreshed states and clears the section when the native read disappears. */
    @Test fun mountedActivityFollowsLiveUpdates() {
        val attempts = mutableStateOf<List<DeviceLinkAttemptFfi>?>(listOf(attempt("live")))
        content { LinkedDevicesHealth(linkActivity = deviceLinkActivityView(attempts.value, emptyList())) }
        compose
            .onNodeWithTag(rowTag("live"))
            .assertTextEquals(context.getString(R.string.link_activity_pending), linkActivityTime(NOW.toULong()))
        compose.runOnIdle { attempts.value = listOf(attempt("live", DeviceLinkAttemptStateFfi.Linked)) }
        compose
            .onNodeWithTag(rowTag("live"))
            .assertTextEquals(context.getString(R.string.link_activity_linked), linkActivityTime(NOW.toULong()))
        compose.runOnIdle { attempts.value = null }
        assertActivityHidden()
    }

    /** The heading is navigable by accessibility and each passive row announces its state and time together. */
    @Test fun headingAndRowsHaveReadOnlyMergedSemantics() {
        content { LinkedDevicesHealth(linkActivity = deviceLinkActivityView(listOf(attempt("passive")), emptyList())) }
        compose
            .onNodeWithText(context.getString(R.string.link_activity_section))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose
            .onNodeWithTag(rowTag("passive"))
            .assertIsDisplayed()
            .assertTextEquals(context.getString(R.string.link_activity_pending), linkActivityTime(NOW.toULong()))
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    }

    /** Every nonterminal status and every terminal reason uses its own localized, noninteractive row label. */
    @Test fun allStatesAndEndReasonsRenderTheirLabels() {
        val state = mutableStateOf<DeviceLinkAttemptStateFfi>(DeviceLinkAttemptStateFfi.Pending)
        content {
            val activity = deviceLinkActivityView(listOf(attempt("status", state.value)), emptyList())
            LinkedDevicesHealth(linkActivity = activity)
        }
        val states =
            listOf(
                DeviceLinkAttemptStateFfi.Pending to R.string.link_activity_pending,
                DeviceLinkAttemptStateFfi.Linking to R.string.link_activity_linking,
                DeviceLinkAttemptStateFfi.Linked to R.string.link_activity_linked,
                DeviceLinkAttemptStateFfi.CannotLink to R.string.link_activity_cannot_link,
            ) + endedLabels().map { (reason, label) -> DeviceLinkAttemptStateFfi.Ended(reason) to label }
        states.forEach { (next, label) ->
            compose.runOnIdle { state.value = next }
            compose
                .onNodeWithTag(rowTag("status"))
                .assertTextEquals(context.getString(label), linkActivityTime(NOW.toULong()))
                .assertHasNoClickAction()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        }
    }

    /** Only a blocked request's row says why, in the same words as the chat list's notice. */
    @Test fun onlyTheBlockedRowGivesAReason() {
        val reasons =
            DeviceLinkEndReasonFfi.entries.filter { linkActivityReason(DeviceLinkAttemptStateFfi.Ended(it)) != null }
        assertEquals(listOf(DeviceLinkEndReasonFfi.REJECTED), reasons)
        val blocked = attempt("blocked").copy(state = DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.REJECTED))
        content { LinkedDevicesHealth(linkActivity = deviceLinkActivityView(listOf(blocked), emptyList())) }
        compose.onNodeWithText(context.getString(R.string.link_request_blocked_reason)).assertIsDisplayed()
    }

    /** A history-only mutation recomposes the real missed read, deduplicating the row and retaining the top notice. */
    @Test fun observedTimeoutRemovesActivityAndPreservesExistingMissedCallout() {
        val history = DeviceLinkAttemptHistory(context, nowSeconds = { NOW })
        history.observe(mapOf(ACCOUNT to timedOut("earlier", NOW - 60)), setOf(ACCOUNT))
        val incoming = listOf(attempt("incoming"))
        content {
            val missed = history.missed(ACCOUNT)
            LinkedDevicesHealth(missedLinks = missed, linkActivity = deviceLinkActivityView(incoming, missed))
        }
        val existingNotice =
            context.getString(R.string.link_request_expired_attempt, linkActivityTime((NOW - 60).toULong()))
        compose.onNodeWithText(existingNotice).assertIsDisplayed()
        compose.onNodeWithTag(rowTag("incoming")).assertIsDisplayed()

        compose.runOnIdle {
            history.observe(mapOf(ACCOUNT to timedOut("incoming", NOW)), setOf(ACCOUNT))
        }

        compose.onNodeWithTag(rowTag("incoming")).assertDoesNotExist()
        assertActivityHidden()
        compose.onNodeWithText(existingNotice).assertIsDisplayed()
        val newNotice = context.getString(R.string.link_request_expired_attempt, linkActivityTime(NOW.toULong()))
        compose.onNodeWithText(newNotice).assertIsDisplayed()
    }

    /** Uses the full production screen so health propagation and missed callout placement are exercised. */
    private fun content(health: () -> LinkedDevicesHealth) {
        val roster = LinkedDeviceRosterState(roster = LinkedDeviceRoster(null, emptyList(), emptyList()))
        compose.setContent {
            WhiteNoiseTheme { LinkedDevicesContent(roster, onBack = {}, health = health()) }
        }
    }

    /** Checks both the section label and its group, so an empty decorative section cannot pass. */
    private fun assertActivityHidden() {
        compose.onNodeWithText(context.getString(R.string.link_activity_section)).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_ACTIVITY_TAG).assertDoesNotExist()
    }

    /** Pins the expected terminal resources independently of the production mapping. */
    private fun endedLabels() =
        listOf(
            DeviceLinkEndReasonFfi.CANCELLED to R.string.link_activity_ended_cancelled,
            DeviceLinkEndReasonFfi.CANCELLED_ELSEWHERE to R.string.link_activity_ended_cancelled_elsewhere,
            DeviceLinkEndReasonFfi.CODES_DIFFER to R.string.link_activity_ended_codes_differ,
            DeviceLinkEndReasonFfi.VERIFICATION_FAILED to R.string.link_activity_ended_verification_failed,
            DeviceLinkEndReasonFfi.TIMED_OUT to R.string.link_activity_ended_timed_out,
            DeviceLinkEndReasonFfi.ANSWERED_ELSEWHERE to R.string.link_activity_ended_answered_elsewhere,
            DeviceLinkEndReasonFfi.CANNOT_LINK to R.string.link_activity_ended_cannot_link,
            DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE to R.string.link_activity_ended_update_other,
            DeviceLinkEndReasonFfi.REJECTED to R.string.link_request_blocked_title,
            DeviceLinkEndReasonFfi.LINK_FAILED to R.string.link_activity_ended_link_failed,
        )

    /** Creates the actual native timeout consumed by the durable missed-request observer. */
    private fun timedOut(
        id: String,
        requestedAt: Long,
    ): DeviceLinkSnapshotFfi {
        val prompt =
            DeviceLinkPromptFfi(
                promptId = id,
                slotIdHex = null,
                requestedAt = requestedAt.toULong(),
                state = DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT),
            )
        return DeviceLinkSnapshotFfi(newDevice = null, prompts = listOf(prompt), moves = emptyList())
    }

    /** Supplies a native row with a fixed, readable receipt timestamp. */
    private fun attempt(
        id: String,
        state: DeviceLinkAttemptStateFfi = DeviceLinkAttemptStateFfi.Pending,
    ) = DeviceLinkAttemptFfi(id, NOW.toULong(), state)

    /** Uses the production row namespace while preserving each opaque attempt ID. */
    private fun rowTag(id: String) = "$LINKED_DEVICES_ACTIVITY_TAG.$id"

    private companion object {
        const val NOW = 1_794_484_800L
        const val ACCOUNT = "activity-account"
    }
}
