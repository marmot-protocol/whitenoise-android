package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementNative
import dev.ipf.whitenoise.android.state.LinkedDeviceSettingsPatch
import dev.ipf.whitenoise.android.state.SignInAlertNotifications
import dev.ipf.whitenoise.android.state.SignInAlertRecord
import dev.ipf.whitenoise.android.state.SignInAlertStore
import dev.ipf.whitenoise.android.state.SignInAlertTier
import dev.ipf.whitenoise.android.state.SignInAlerts
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.state.signInAlertsApply
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every account type that receives sign-in alerts, including external signers, can clear a recognized sign-in without
 * rejecting it (#5217), and rejecting one asks first. External signers see the same questions as local keys (#4114).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class SignInReviewExternalSignerCoverageTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Answering Yes to the only open question clears an external-signer account's alert. */
    @Test
    fun externalSignerRecognizesASignInAndClearsTheAlert() {
        val externalAccount =
            stateBAccount(ACCOUNT_REF, ACCOUNT_ID).copy(
                localSigning = false,
                externalSigning = true,
                signedOut = false,
                unlinked = false,
            )
        assertTrue(signInAlertsApply(externalAccount))

        val fixture = mount(signIn("slot").copy(otherPqKey = true))
        assertEquals(SignInAlertTier.Review, fixture.alerts.snapshot(ACCOUNT_REF)?.tier)

        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performScrollTo().performClick()
        compose.waitForIdle()
        fixture.publish()
        assertEquals(setOf("slot"), fixture.alerts.mine(ACCOUNT_ID))
        assertEquals(SignInAlertTier.Passive, fixture.alerts.snapshot(ACCOUNT_REF)?.tier)
        assertTrue(fixture.notifications.withdrawn)
        assertEquals(listOf("slot" to SignInResponseFfi.NOT_NOW), fixture.native.sent)
    }

    /** An external-signer account can clear a sign-in that was settled on another device. */
    @Test
    fun externalSignerClearsASignInSettledElsewhere() {
        val fixture = mount(signIn("slot").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE))
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("slot" to SignInResponseFfi.DISMISS), fixture.native.sent)
        assertTrue(fixture.native.current.isEmpty())
    }

    /** A rejection has lasting consequences, so No asks first and Cancel leaves the sign-in alone. */
    @Test
    fun rejectingNeedsConfirmation() {
        val fixture = mount(signIn("slot"))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.sign_in_reject_warning)).assertExists()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()
        compose.runOnIdle { assertTrue(fixture.native.sent.isEmpty()) }
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).performClick()
        compose.waitForIdle()
        assertEquals(listOf("slot" to SignInResponseFfi.REJECT), fixture.native.sent)
    }

    /** If another device links the sign-in while the confirmation is open, the question goes away unanswered. */
    @Test
    fun linkingElsewhereDuringTheConfirmationWithdrawsIt() {
        val fixture = mount(signIn("slot"))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertExists()
        compose.runOnIdle {
            fixture.native.current = listOf(signIn("slot").copy(state = UnrecognizedSignInStateFfi.LINKED_ELSEWHERE))
            runBlocking { fixture.signIns.refresh() }
        }
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).assertExists()
        compose.runOnIdle { assertTrue(fixture.native.sent.isEmpty()) }
    }

    /** Shows the Devices rows and dialogs for an external-signer account with [initial] waiting. */
    private fun mount(initial: UnrecognizedSignInFfi): ExternalSignerFixture {
        val notifications = RecordingNotifications()
        val alerts = SignInAlerts(InMemoryAlertStore(), notifications)
        val native = FakeSignInReviewNative(listOf(initial))
        val signIns =
            SignInReviewController(
                accountRef = ACCOUNT_REF,
                native = native,
                keepMine = { slot -> alerts.markMine(ACCOUNT_REF, ACCOUNT_ID, slot) },
            )
        runBlocking { signIns.refresh() }
        val management =
            DeviceManagement(LinkedDeviceManagementController(ACCOUNT_REF, NoOpManagementNative()), signIns)
        val rejectingSlot = mutableStateOf<String?>(null)
        val showSignIns = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                WhiteNoiseTheme {
                    val scope = rememberCoroutineScope()
                    val review = SignInReviewState(signIns.list, mine = alerts.mine(ACCOUNT_ID))
                    val reviewActions =
                        signInReviewActions(management, scope) { rejectingSlot.value = it.rejectingSlot }
                    if (showSignIns.value) {
                        SignInReviewPage(review, reviewActions) { showSignIns.value = false }
                    } else {
                        LinkedDevicesContent(
                            fixtureRosterState(),
                            onBack = {},
                            health = LinkedDevicesHealth(review = review),
                            actions = LinkedDevicesActions(review = reviewActions),
                            onOpenSignInReview = { showSignIns.value = true },
                        )
                    }
                    LinkedDevicesDialogs(
                        management = management,
                        auth = DeviceLinkActionAuth { _, _ -> },
                        rejectingSlot = rejectingSlot.value,
                        repairing = false,
                        onRepaired = {},
                        onClose = { rejectingSlot.value = null },
                    )
                }
            }
        }
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).performClick()
        return ExternalSignerFixture(alerts, notifications, native, signIns).also(ExternalSignerFixture::publish)
    }

    private class ExternalSignerFixture(
        val alerts: SignInAlerts,
        val notifications: RecordingNotifications,
        val native: FakeSignInReviewNative,
        val signIns: SignInReviewController,
    ) {
        fun publish() {
            alerts.publish(ACCOUNT_REF, ACCOUNT_ID, native.current, emptyList())
        }
    }

    private class InMemoryAlertStore : SignInAlertStore {
        private val records = mutableMapOf<String, SignInAlertRecord>()

        override fun read(accountIdHex: String): SignInAlertRecord = records[accountIdHex] ?: SignInAlertRecord()

        override fun write(
            accountIdHex: String,
            record: SignInAlertRecord,
        ) {
            records[accountIdHex] = record
        }
    }

    private class RecordingNotifications : SignInAlertNotifications {
        var shown = 0
        var withdrawn = false

        override fun shownReviewCount(accountRef: String): Int = shown

        override fun postReview(
            accountRef: String,
            count: Int,
            alert: Boolean,
        ): Boolean {
            shown = count
            withdrawn = false
            return true
        }

        override fun withdrawReview(accountRef: String) {
            shown = 0
            withdrawn = true
        }

        override fun postCompromise(accountRef: String): Boolean = true

        override fun withdrawCompromise(accountRef: String) = Unit
    }

    private class NoOpManagementNative : LinkedDeviceManagementNative {
        override suspend fun renameLinkedDevice(
            accountRef: String,
            slotIdHex: String,
            label: String,
        ) = Unit

        override suspend fun updateLinkedDeviceSettings(
            accountRef: String,
            slotIdHex: String,
            patch: LinkedDeviceSettingsPatch,
        ) = Unit

        override suspend fun removeLinkedDevice(
            accountRef: String,
            slotIdHex: String,
        ) = Unit

        override suspend fun removedDeviceLeftoverChats(accountRef: String): UInt = 0u

        override suspend fun chatsClosedToLinkedDevices(accountRef: String) = emptyList<ChatClosedToLinkedDevicesFfi>()

        override suspend fun keyPackageRefreshOverdue(accountRef: String): Boolean = false

        override suspend fun repairNeedsConfirmation(accountRef: String): Boolean = false

        override suspend fun resetDeviceGroupForRepair(accountRef: String) = Unit
    }

    private class FakeSignInReviewNative(
        initial: List<UnrecognizedSignInFfi>,
    ) : SignInReviewNative {
        var current: List<UnrecognizedSignInFfi> = initial
        val sent = mutableListOf<Pair<String, SignInResponseFfi>>()

        override suspend fun unrecognizedSignIns(accountRef: String): List<UnrecognizedSignInFfi> = current

        override suspend fun checkSignIns(accountRef: String): List<UnrecognizedSignInFfi> = current

        override suspend fun answerSignIn(
            accountRef: String,
            slotIdHex: String,
            response: SignInResponseFfi,
        ) {
            sent += slotIdHex to response
            current =
                when (response) {
                    SignInResponseFfi.NOT_NOW ->
                        current.map { item ->
                            if (item.slotIdHex == slotIdHex) {
                                item.copy(state = UnrecognizedSignInStateFfi.NOT_NOW)
                            } else {
                                item
                            }
                        }
                    SignInResponseFfi.DISMISS -> current.filterNot { it.slotIdHex == slotIdHex }
                    SignInResponseFfi.REJECT -> current
                }
        }

        override suspend fun compromiseWarning(accountRef: String): List<CompromiseWarningItemFfi> = emptyList()

        override suspend fun dismissCompromiseWarning(accountRef: String) = Unit

        override suspend fun startedFresh(accountRef: String): Boolean = false

        override suspend fun startFresh(accountRef: String) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "amber"
        const val ACCOUNT_ID = "1111111111111111111111111111111111111111111111111111111111111111"
    }
}
