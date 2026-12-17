package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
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
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every account type that receives sign-in review alerts, including external signers, can clear a recognized sign-in
 * non-destructively (Mine, don't link, Not now, or Dismiss) through the production review route without forcing
 * Reject (#5217).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class SignInReviewExternalSignerCoverageTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun externalSignerRouteAllowsMineAndNotNowAndClearsAlerts() {
        val externalAccount =
            stateBAccount(ACCOUNT_REF, ACCOUNT_ID).copy(
                localSigning = false,
                externalSigning = true,
                signedOut = false,
                unlinked = false,
            )
        assertTrue(signInAlertsApply(externalAccount))

        val fixture = mountExternalSignerDialogs(listOf(signIn("slot-mine"), signIn("slot-not-now")), "slot-mine")
        assertEquals(SignInAlertTier.Review, fixture.alerts.snapshot(ACCOUNT_REF)?.tier)

        compose.onNodeWithText(context.getString(R.string.sign_in_detail_new)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_new_external_signer)).assertExists()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performClick()
        compose.waitForIdle()
        fixture.publish()
        assertEquals(setOf("slot-mine"), fixture.alerts.mine(ACCOUNT_ID))
        assertEquals(SignInAlertTier.Review, fixture.alerts.snapshot(ACCOUNT_REF)?.tier)

        fixture.reviewingSlot.value = "slot-not-now"
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).performClick()
        compose.waitForIdle()
        fixture.publish()
        assertEquals(SignInAlertTier.Passive, fixture.alerts.snapshot(ACCOUNT_REF)?.tier)
        assertTrue(fixture.notifications.withdrawn)
        assertEquals(
            listOf("slot-mine" to SignInResponseFfi.NOT_NOW, "slot-not-now" to SignInResponseFfi.NOT_NOW),
            fixture.native.sent,
        )
    }

    @Test
    fun externalSignerRouteAllowsDismissAndEarlierDeviceNotNow() {
        val fixture =
            mountExternalSignerDialogs(
                listOf(
                    signIn("slot-dismiss").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE),
                    signIn("slot-before", beforeThisDevice = true),
                ),
                initialSlot = "slot-dismiss",
            )

        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performClick()
        compose.waitForIdle()
        assertFalse(fixture.native.current.any { it.slotIdHex == "slot-dismiss" })

        fixture.reviewingSlot.value = "slot-before"
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_before)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_before_external_signer)).assertExists()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).performClick()
        compose.waitForIdle()
        assertEquals(
            listOf("slot-dismiss" to SignInResponseFfi.DISMISS, "slot-before" to SignInResponseFfi.NOT_NOW),
            fixture.native.sent,
        )
    }

    /** A changed key adds a pairing action only for local signers. Recognition must still work without it. */
    @Test
    fun externalSignerCanRecognizeAnotherKeyWithoutPairing() {
        val slot = "slot-changed"
        val fixture = mountExternalSignerDialogs(listOf(signIn(slot).copy(otherPqKey = true)), slot)

        compose.onNodeWithTag(SIGN_IN_LINK_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).assertExists()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertExists()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performClick()
        compose.waitForIdle()
        fixture.publish()
        assertEquals(setOf(slot), fixture.alerts.mine(ACCOUNT_ID))
        assertEquals(listOf(slot to SignInResponseFfi.NOT_NOW), fixture.native.sent)
    }

    @Test
    fun routePassesCanLinkIntoDialogWithoutBlockingLocalReviewAnswers() {
        val routeSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesRoute.kt")
        val pagesBody = routeSource.functionBody("LinkedDevicesPages")
        val dialogsBody = routeSource.functionBody("LinkedDevicesDialogs")
        val dialogSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/devices/SignInReviewDialog.kt")
        val dismissals = dialogSource.functionBody("SignInReviewDismissals")

        assertTrue(
            "LinkedDevicesPages must forward controller.canLink to LinkedDevicesDialogs",
            "LinkedDevicesDialogs(management, auth, mine, controller.canLink," in pagesBody,
        )
        assertTrue(
            "LinkedDevicesDialogs must forward canLink to SignInReviewDialog",
            "canLink = canLink," in dialogsBody,
        )
        assertFalse("LinkedDevicesRoute must not pass readOnlyReview", "readOnlyReview" in routeSource)
        assertFalse("SignInReviewDialog must not gate local answers on readOnly", "readOnly" in dialogSource)
        assertFalse(
            "Local review answers must not depend on the separate pairing permission",
            "canLink" in dismissals,
        )
    }

    private fun mountExternalSignerDialogs(
        initialSignIns: List<UnrecognizedSignInFfi>,
        initialSlot: String,
    ): ExternalSignerFixture {
        val notifications = RecordingNotifications()
        val alerts = SignInAlerts(InMemoryAlertStore(), notifications)
        val native = FakeSignInReviewNative(initialSignIns)
        val signInController =
            SignInReviewController(
                accountRef = ACCOUNT_REF,
                native = native,
                keepMine = { slot -> alerts.markMine(ACCOUNT_REF, ACCOUNT_ID, slot) },
            )
        runBlocking { signInController.refresh() }
        val management =
            DeviceManagement(
                LinkedDeviceManagementController(ACCOUNT_REF, NoOpManagementNative()),
                signInController,
            )
        val reviewingSlot = mutableStateOf<String?>(initialSlot)
        compose.setContent {
            WhiteNoiseTheme {
                LinkedDevicesDialogs(
                    management = management,
                    auth = DeviceLinkActionAuth { _, _ -> },
                    mine = alerts.mine(ACCOUNT_ID),
                    canLink = false,
                    reviewingSlot = reviewingSlot.value,
                    repairing = false,
                    onRepaired = {},
                    onClose = { reviewingSlot.value = null },
                )
            }
        }
        return ExternalSignerFixture(alerts, notifications, native, reviewingSlot).also(ExternalSignerFixture::publish)
    }

    private class ExternalSignerFixture(
        val alerts: SignInAlerts,
        val notifications: RecordingNotifications,
        val native: FakeSignInReviewNative,
        val reviewingSlot: MutableState<String?>,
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
