package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-wide sign-in alerts publish MDK's state, announce each thing once and keep only this device's choices. */
class SignInAlertsTest {
    private class Recorder : SignInAlertNotifications {
        val calls = mutableListOf<String>()
        val activeReviews = mutableMapOf<String, Int>()
        var canPost = true

        override fun shownReviewCount(accountRef: String): Int = activeReviews[accountRef] ?: 0

        override fun postReview(
            accountRef: String,
            count: Int,
            alert: Boolean,
        ): Boolean {
            if (!canPost) return false
            calls += "review:$accountRef:$count:$alert"
            activeReviews[accountRef] = count
            return true
        }

        override fun withdrawReview(accountRef: String) {
            calls += "withdraw-review:$accountRef"
            activeReviews.remove(accountRef)
        }

        override fun postCompromise(accountRef: String): Boolean {
            if (!canPost) return false
            calls += "compromise:$accountRef"
            return true
        }

        override fun withdrawCompromise(accountRef: String) {
            calls += "withdraw-compromise:$accountRef"
        }
    }

    private class Store : SignInAlertStore {
        val records = mutableMapOf<String, SignInAlertRecord>()

        override fun read(accountIdHex: String) = records[accountIdHex] ?: SignInAlertRecord()

        override fun write(
            accountIdHex: String,
            record: SignInAlertRecord,
        ) {
            records[accountIdHex] = record
        }
    }

    private val recorder = Recorder()
    private val store = Store()
    private val alerts = SignInAlerts(store, recorder)

    private fun publish(
        signIns: List<UnrecognizedSignInFfi> = emptyList(),
        warnings: List<CompromiseWarningItemFfi> = emptyList(),
    ) = alerts.publish(ACCOUNT, ID, signIns, warnings)

    @Test
    fun aNewSignInNotifiesOnceAndShowsReview() {
        publish(listOf(alertSignIn("a")))
        publish(listOf(alertSignIn("a")))
        assertEquals(listOf("review:$ACCOUNT:1:true", "withdraw-compromise:$ACCOUNT"), recorder.calls.distinct())
        assertEquals(1, recorder.calls.count { it.startsWith("review:") })
        assertEquals(SignInAlertTier.Review, alerts.snapshot(ACCOUNT)?.tier)
    }

    @Test
    fun announcementsSurviveARestart() {
        publish(listOf(alertSignIn("a")))
        val restarted = Recorder()
        SignInAlerts(store, restarted).publish(ACCOUNT, ID, listOf(alertSignIn("a")), emptyList())
        assertTrue(restarted.calls.none { it.startsWith("review:") })
    }

    @Test
    fun aRestartUpdatesTheCountOnlyWhileTheReviewIsStillShown() {
        val signIns = listOf(alertSignIn("a"), alertSignIn("b"), alertSignIn("c"))
        publish(signIns)
        recorder.calls.clear()
        val restarted = SignInAlerts(store, recorder)
        restarted.publish(ACCOUNT, ID, signIns.take(2), emptyList())
        recorder.activeReviews.clear()
        restarted.publish(ACCOUNT, ID, signIns.take(1), emptyList())
        assertEquals(listOf("review:$ACCOUNT:2:false"), recorder.calls.filter { it.startsWith("review:") })
    }

    @Test
    fun deniedNotificationsAreRetriedAfterPermissionIsGranted() {
        recorder.canPost = false
        val signIns = listOf(alertSignIn("a"))
        val warnings = listOf(alertWarning("b"))
        publish(signIns, warnings)
        recorder.canPost = true
        publish(signIns, warnings)
        assertEquals(listOf("review:$ACCOUNT:1:true", "compromise:$ACCOUNT"), recorder.calls)
    }

    @Test
    fun mineEndsTheReviewAndWithdraws() {
        publish(listOf(alertSignIn("a")))
        recorder.calls.clear()
        alerts.markMine(ACCOUNT, ID, "a")
        assertEquals(SignInAlertTier.Passive, alerts.snapshot(ACCOUNT)?.tier)
        assertTrue("withdraw-review:$ACCOUNT" in recorder.calls)
        assertEquals(setOf("a"), alerts.mine(ID))
    }

    @Test
    fun aSignInMarkedMineNeverNotifies() {
        alerts.markMine(ACCOUNT, ID, "a")
        publish(listOf(alertSignIn("a")))
        assertTrue(recorder.calls.none { it.startsWith("review:") })
        assertEquals(SignInAlertTier.Passive, alerts.snapshot(ACCOUNT)?.tier)
    }

    @Test
    fun aSignInSetAsideWithdraws() {
        publish(listOf(alertSignIn("a")))
        recorder.calls.clear()
        publish(listOf(alertSignIn("a", state = UnrecognizedSignInStateFfi.NOT_NOW)))
        assertTrue("withdraw-review:$ACCOUNT" in recorder.calls)
    }

    @Test
    fun aWarningNotifiesOnceAndAlertsOnce() {
        publish(warnings = listOf(alertWarning("a")))
        publish(warnings = listOf(alertWarning("a")))
        assertEquals(1, recorder.calls.count { it == "compromise:$ACCOUNT" })
        assertEquals(SignInAlertTier.Compromise, alerts.snapshot(ACCOUNT)?.tier)
        assertEquals(1, alerts.snapshot(ACCOUNT)?.alertDue?.size)
        alerts.alertShown(ACCOUNT, listOf(alertWarning("a")))
        assertEquals(0, alerts.snapshot(ACCOUNT)?.alertDue?.size)
        assertEquals(SignInAlertTier.Compromise, alerts.snapshot(ACCOUNT)?.tier)
    }

    @Test
    fun aNewWarningItemIsDueAgain() {
        publish(warnings = listOf(alertWarning("a")))
        publish(warnings = listOf(alertWarning("a"), alertWarning("b")))
        alerts.alertShown(ACCOUNT, listOf(alertWarning("a")))
        assertEquals(listOf("b"), alerts.snapshot(ACCOUNT)?.alertDue?.map { it.slotIdHex })
        assertEquals(2, recorder.calls.count { it == "compromise:$ACCOUNT" })
    }

    @Test
    fun aHiddenWarningWithdraws() {
        publish(warnings = listOf(alertWarning("a")))
        recorder.calls.clear()
        publish()
        assertTrue("withdraw-compromise:$ACCOUNT" in recorder.calls)
        assertEquals(SignInAlertTier.Passive, alerts.snapshot(ACCOUNT)?.tier)
    }

    @Test
    fun accountsAreKeptApart() {
        publish(listOf(alertSignIn("a")))
        alerts.publish("other", "other-id", emptyList(), emptyList())
        assertEquals(SignInAlertTier.Passive, alerts.snapshot("other")?.tier)
        assertTrue(recorder.calls.none { it.startsWith("review:other") })
    }

    @Test
    fun forgettingWithdrawsBoth() {
        publish(listOf(alertSignIn("a")), listOf(alertWarning("a")))
        recorder.calls.clear()
        alerts.forget(ACCOUNT)
        assertNull(alerts.snapshot(ACCOUNT))
        assertEquals(listOf("withdraw-review:$ACCOUNT", "withdraw-compromise:$ACCOUNT"), recorder.calls)
    }

    @Test
    fun aDevicesRequestEndsWhenOpened() {
        alerts.requestDevices(ACCOUNT)
        val first = alerts.devicesRequest!!
        alerts.requestDevices(ACCOUNT)
        val second = alerts.devicesRequest!!
        alerts.updateDevicesRequest(first, first.copy(accountOpened = true))
        assertEquals(second, alerts.devicesRequest)
        alerts.updateDevicesRequest(second, second.copy(accountOpened = true))
        val opened = alerts.devicesRequest!!
        assertTrue(opened.accountOpened)
        alerts.updateDevicesRequest(first)
        assertEquals(opened, alerts.devicesRequest)
        alerts.updateDevicesRequest(opened)
        assertNull(alerts.devicesRequest)
    }

    @Test
    fun linkReportCanWaitForUnlockButCannotOverrideNewerNavigation() {
        alerts.requestDevices(ACCOUNT, linkReportGeneration = 2)
        val queued = checkNotNull(alerts.devicesRequest)
        assertFalse(queued.isStaleLinkReport(ACCOUNT, runtimeGeneration = 2))
        assertTrue(queued.isStaleLinkReport("other", runtimeGeneration = 2))
        assertTrue(queued.isStaleLinkReport(ACCOUNT, runtimeGeneration = 3))
        alerts.updateDevicesRequest(queued, queued.copy(accountOpened = true))
        assertEquals(2, alerts.devicesRequest?.linkReportGeneration)
        alerts.requestDevices("other")
        val explicit = alerts.devicesRequest
        alerts.requestDevices(ACCOUNT, linkReportGeneration = 2)
        assertEquals(explicit, alerts.devicesRequest)
    }

    private companion object {
        const val ACCOUNT = "account"
        const val ID = "account-id"
    }
}
