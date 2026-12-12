package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SignInAlertNotifications
import dev.ipf.whitenoise.android.state.SignInAlertRecord
import dev.ipf.whitenoise.android.state.SignInAlertStore
import dev.ipf.whitenoise.android.state.SignInAlertTier
import dev.ipf.whitenoise.android.state.SignInAlerts
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.state.signInAlertsApply
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Every account type that receives sign-in review alerts, including external signers, can clear a recognized sign-in
 * non-destructively (Mine, don't link, Not now, or Dismiss) without forcing Reject (#5217).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class SignInReviewExternalSignerCoverageTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun externalSignerDialogAllowsMineNotNowAndDismissWithoutLinkingCopy() {
        var markedMine = 0
        val answers = mutableListOf<SignInResponseFfi>()
        compose.setUiOtherContent {
            SignInReviewDialog(
                signIn = signIn("slot-1"),
                onAnswer = { answers += it },
                onClose = {},
                onMine = { markedMine++ },
                canLink = false,
            )
        }
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_new)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_new_external_signer)).assertExists()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).performClick()
        compose.runOnIdle {
            assertEquals(1, markedMine)
            assertEquals(listOf(SignInResponseFfi.NOT_NOW), answers)
        }
    }

    @Test
    fun externalSignerMineAndNotNowClearReviewTierAndWithdrawNotification() =
        runBlocking {
            val externalAccount =
                stateBAccount(ACCOUNT_REF, ACCOUNT_ID).copy(
                    localSigning = false,
                    externalSigning = true,
                    signedOut = false,
                    unlinked = false,
                )
            assertTrue(signInAlertsApply(externalAccount))

            val store = InMemoryAlertStore()
            val notifications = RecordingNotifications()
            val alerts = SignInAlerts(store, notifications)
            val native = FakeSignInReviewNative(listOf(signIn("slot-a"), signIn("slot-b")))
            val controller =
                SignInReviewController(
                    accountRef = ACCOUNT_REF,
                    native = native,
                    keepMine = { slot -> alerts.markMine(ACCOUNT_REF, ACCOUNT_ID, slot) },
                )

            alerts.publish(ACCOUNT_REF, ACCOUNT_ID, native.current, emptyList())
            assertEquals(SignInAlertTier.Review, alerts.snapshot(ACCOUNT_REF)?.tier)

            controller.markMine(native.current.first { it.slotIdHex == "slot-a" })
            alerts.publish(ACCOUNT_REF, ACCOUNT_ID, native.current, emptyList())
            assertEquals(SignInAlertTier.Review, alerts.snapshot(ACCOUNT_REF)?.tier)
            assertEquals(setOf("slot-a"), alerts.mine(ACCOUNT_ID))

            controller.answer("slot-b", SignInResponseFfi.NOT_NOW)
            alerts.publish(ACCOUNT_REF, ACCOUNT_ID, native.current, emptyList())
            assertEquals(SignInAlertTier.Passive, alerts.snapshot(ACCOUNT_REF)?.tier)
            assertTrue(notifications.withdrawn)
            assertEquals(
                listOf("slot-a" to SignInResponseFfi.NOT_NOW, "slot-b" to SignInResponseFfi.NOT_NOW),
                native.sent,
            )
        }

    @Test
    fun routePassesCanLinkWithoutBlockingLocalReviewAnswers() {
        val routeSource = sourceFile("app/src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesRoute.kt")
        val dialogSource = sourceFile("app/src/main/java/dev/ipf/whitenoise/android/ui/devices/SignInReviewDialog.kt")

        assertTrue("LinkedDevicesRoute must pass controller.canLink", "controller.canLink" in routeSource)
        assertFalse("LinkedDevicesRoute must not pass readOnlyReview", "readOnlyReview" in routeSource)
        assertFalse("SignInReviewDialog must not gate local answers on readOnly", "readOnly" in dialogSource)
    }

    private fun sourceFile(relativePath: String): String =
        generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .map { File(it, relativePath) }
            .first(File::isFile)
            .readText()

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
            if (response == SignInResponseFfi.NOT_NOW) {
                current =
                    current.map { item ->
                        if (item.slotIdHex == slotIdHex) item.copy(state = UnrecognizedSignInStateFfi.NOT_NOW) else item
                    }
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
