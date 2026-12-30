package dev.ipf.whitenoise.android.state

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** #4115: an unlinked account is wiped only with the setting on; a failed wipe falls back to the notice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnlinkedDeviceWipeTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private var wipeTarget: Any? = null
    private var localCleanupCompleted = true
    private var eventStream: Job? = null
    private var wipeRanInEventStream: Boolean? = null
    private var accountListFails = false

    private fun account(
        label: String,
        unlinked: Boolean = false,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex =
            label
                .hashCode()
                .toUInt()
                .toString(16)
                .padStart(8, '0'),
        localSigning = true,
        externalSigning = false,
        signedOut = unlinked,
        running = !unlinked,
        unlinked = unlinked,
    )

    private fun listing() =
        listOfNotNull(
            account(UNLINKED, unlinked = true).takeUnless { wipeTarget != null && localCleanupCompleted },
            account(OTHER),
        )

    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    wipeTarget = arguments?.firstOrNull()
                    val wipeJob = (arguments?.lastOrNull() as? Continuation<*>)?.context?.get(Job)
                    wipeRanInEventStream = eventStream?.let { stream -> wipeJob?.descendsFrom(stream) }
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures = emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = localCleanupCompleted, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" -> listing().also { check(!accountListFails) { "account list unavailable" } }
                "signInAccount" -> Unit
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> null
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "UnlinkedDeviceWipeMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> {
                    val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                    val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                    continuation.resumeWithException(failure)
                    COROUTINE_SUSPENDED
                }
            }
        } as MarmotInterface

    private fun appState(
        active: String,
        unlinkedAtStart: Boolean = false,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(UNLINKED, unlinked = unlinkedAtStart), account(OTHER)),
            activeAccountRef = active,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }

    private fun Job.descendsFrom(ancestor: Job): Boolean = ancestor.children.any { it == this || descendsFrom(it) }

    /** Runs the main looper until [done], since the wipe runs on the app's main-thread mutation scope. */
    private fun awaitMain(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "the automatic wipe did not finish" }
            Thread.sleep(2)
        }
    }

    @Test
    fun theSettingIsOffUntilTurnedOnAndRemembered() {
        assertFalse(appState(active = OTHER).wipeWhenUnlinked)
        appState(active = OTHER).wipeWhenUnlinked = true
        assertTrue(appState(active = OTHER).wipeWhenUnlinked)
    }

    @Test
    fun withTheSettingOffTheUnlinkedAccountStaysUntilRemovedByHand() =
        runBlocking {
            val state = appState(active = OTHER)
            state.presentDeviceUnlinked(UNLINKED)
            assertNull(wipeTarget)
            assertTrue(state.accounts.any { it.label == UNLINKED })
            assertEquals(UNLINKED, state.toast?.unlinkedAccount)
        }

    @Test
    fun withTheSettingOnAnInactiveUnlinkedAccountIsWipedAndTheUserIsTold() =
        runBlocking {
            val state = appState(active = OTHER).apply { wipeWhenUnlinked = true }
            state.presentDeviceUnlinked(UNLINKED)
            awaitMain { state.toast != null }
            assertEquals(UNLINKED, wipeTarget)
            assertFalse(state.accounts.any { it.label == UNLINKED })
            assertEquals(OTHER, state.activeAccountRef)
            val detail = state.toast?.detail as? AppText.Resource
            assertEquals(R.string.device_unlinked_wiped_detail, detail?.resId)
            assertNull(state.toast?.unlinkedAccount)
            assertFalse(state.wipeInProgress)
        }

    @Test
    fun withTheSettingOnTheActiveUnlinkedAccountIsWipedAndTheOtherProfileOpens() =
        runBlocking {
            val state = appState(active = UNLINKED).apply { wipeWhenUnlinked = true }
            state.presentDeviceUnlinked(UNLINKED)
            awaitMain { state.toast != null }
            assertEquals(UNLINKED, wipeTarget)
            assertFalse(state.accounts.any { it.label == UNLINKED })
            assertEquals(OTHER, state.activeAccountRef)
        }

    @Test
    fun aWipeThatDoesNotDeleteTheCopyFallsBackToTheNotice() =
        runBlocking {
            localCleanupCompleted = false
            val state = appState(active = OTHER).apply { wipeWhenUnlinked = true }
            state.presentDeviceUnlinked(UNLINKED)
            awaitMain { state.toast != null }
            assertEquals(UNLINKED, wipeTarget)
            assertEquals(UNLINKED, state.toast?.unlinkedAccount)
            assertNotNull(state.pendingWipeReport)
            assertFalse(state.wipeInProgress)
        }

    /** A wipe that deletes the account ends its invitation result and Retry action. A refused one keeps both. */
    @Test
    fun onlyACompletedWipeRetiresTheAccountsInviteResultAndRetry() =
        runMainLooperTest {
            for (completed in listOf(false, true)) {
                val state = appState(active = OTHER)
                val owner = state.profileGroupInvites
                val failure = ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("fail"), "report"))
                val targets = listOf(ProfileGroupInviteTarget("group", "Family"))
                assertTrue(owner.start(OTHER, "invitee", "Alex", targets, stillOwned = { true }) { _, _ -> failure })
                shadowOf(Looper.getMainLooper()).idle()
                val terminal = checkNotNull(owner.state.value)
                assertTrue(terminal.canRetry)
                localCleanupCompleted = completed
                assertEquals(completed, checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
                assertEquals(OTHER, wipeTarget)
                assertEquals(if (completed) null else terminal, owner.state.value)
                assertEquals(!completed, owner.retry(terminal.id))
            }
        }

    @Test
    fun theWipeRunsOutsideTheEventStreamThatReportedTheUnlink() =
        runBlocking {
            // Wiping the active profile stops the event stream and waits for it, so a wipe inside it waits forever.
            val state = appState(active = UNLINKED).apply { wipeWhenUnlinked = true }
            val stream = Job().also { eventStream = it }
            withContext(stream) { state.presentDeviceUnlinked(UNLINKED) }
            awaitMain { state.toast != null }
            assertEquals(UNLINKED, wipeTarget)
            assertEquals(false, wipeRanInEventStream)
            stream.cancel()
        }

    @Test
    fun withTheSettingOnAnAccountUnlinkedWhileTheAppWasClosedIsWipedAtStartup() {
        appState(active = UNLINKED).wipeWhenUnlinked = true
        val state = appState(active = UNLINKED, unlinkedAtStart = true)
        state.wipeAccountsUnlinkedWhileAway()
        awaitMain { state.toast != null }
        assertEquals(UNLINKED, wipeTarget)
        assertFalse(state.accounts.any { it.label == UNLINKED })
        assertEquals(OTHER, state.activeAccountRef)
        assertEquals(R.string.device_unlinked_wiped_detail, (state.toast?.detail as? AppText.Resource)?.resId)
    }

    @Test
    fun turningTheSettingOnKeepsAnAccountTheUserAlreadyKeptAfterItsUnlink() {
        appState(active = OTHER, unlinkedAtStart = true).wipeWhenUnlinked = true
        val state = appState(active = OTHER, unlinkedAtStart = true)
        state.wipeAccountsUnlinkedWhileAway()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(wipeTarget)
        assertTrue(state.accounts.any { it.label == UNLINKED })
        assertFalse(state.wipeInProgress)
    }

    /** The user kept the account when its unlink was announced, though the list in memory still shows it linked. */
    @Test
    fun anUnlinkAnnouncedWithTheSettingOffStaysKeptWhenTheSettingIsTurnedOnFromAStaleList() =
        runBlocking {
            appState(active = OTHER).presentDeviceUnlinked(UNLINKED)
            appState(active = OTHER).wipeWhenUnlinked = true
            val state = appState(active = OTHER, unlinkedAtStart = true)
            state.wipeAccountsUnlinkedWhileAway()
            shadowOf(Looper.getMainLooper()).idle()
            state.presentDeviceUnlinked(UNLINKED)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("neither the startup sweep nor a later unlink event wipes a kept account", wipeTarget)
            assertTrue(state.accounts.any { it.label == UNLINKED })
            assertEquals(UNLINKED, state.toast?.unlinkedAccount)
        }

    /** Turning the setting on reads MDK's list first and keeps an account MDK already unlinked. */
    @Test
    fun turningTheSettingOnKeepsAnAccountMdkUnlinkedBeforeTheListInMemoryShowedIt() =
        runBlocking {
            val state = appState(active = OTHER)
            assertFalse(state.accounts.first { it.label == UNLINKED }.unlinked)
            assertTrue(state.turnOnWipeWhenUnlinked())
            state.wipeAccountsUnlinkedWhileAway()
            state.presentDeviceUnlinked(UNLINKED)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(state.wipeWhenUnlinked)
            assertNull("an account unlinked before the setting was on is kept", wipeTarget)
            assertEquals(UNLINKED, state.toast?.unlinkedAccount)
        }

    @Test
    fun theSettingStaysOffWhenTheAccountListCannotBeReadOrTheSwitchWasTurnedOffMeanwhile() =
        runBlocking {
            assertFalse(appState(active = OTHER).turnOnWipeWhenUnlinked(stillWanted = { false }))
            assertFalse(appState(active = OTHER).wipeWhenUnlinked)
            accountListFails = true
            assertFalse(appState(active = OTHER).turnOnWipeWhenUnlinked())
            assertFalse(appState(active = OTHER).wipeWhenUnlinked)
        }

    @Test
    fun thePrivacySwitchTurnsTheSettingOnOnlyThroughAFreshAccountListRead() {
        val screen = appModuleSource(PRIVACY_SCREEN_PATH)
        assertTrue("turnOnWipeWhenUnlinked" in screen)
        assertFalse("the switch must not turn the setting on from memory", "wipeWhenUnlinked = it" in screen)
        assertTrue("appState.wipeWhenUnlinked = false" in screen)
    }

    /** Another wipe runs when startup looks for accounts unlinked while away; such an account waits its turn. */
    @Test
    fun theStartupSweepWaitsForAWipeAlreadyRunningAndThenWipes() {
        appState(active = OTHER).wipeWhenUnlinked = true
        val state = appState(active = OTHER, unlinkedAtStart = true).apply { wipeInProgress = true }
        state.wipeAccountsUnlinkedWhileAway()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(wipeTarget)
        state.wipeInProgress = false
        Snapshot.sendApplyNotifications()
        awaitMain { state.toast != null }
        assertEquals(UNLINKED, wipeTarget)
        assertFalse(state.accounts.any { it.label == UNLINKED })
        assertFalse(state.wipeInProgress)
    }

    /** Two accounts unlinked at once: the second unlink waits for the first wipe instead of only showing the notice. */
    @Test
    fun anUnlinkReportedWhileAnotherWipeRunsIsWipedOnceThatWipeEnds() {
        val state = appState(active = OTHER).apply { wipeWhenUnlinked = true }
        state.wipeInProgress = true
        runBlocking { state.presentDeviceUnlinked(UNLINKED) }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(wipeTarget)
        assertNull("the notice is not shown for an unlink that is waiting to be wiped", state.toast)
        state.wipeInProgress = false
        Snapshot.sendApplyNotifications()
        awaitMain { state.toast != null }
        assertEquals(UNLINKED, wipeTarget)
        assertEquals(R.string.device_unlinked_wiped_detail, (state.toast?.detail as? AppText.Resource)?.resId)
    }

    /** A wipe the user chose but the app stopped before it started is not kept, so the next startup tries again. */
    @Test
    fun aChosenWipeThatCouldNotStartIsRetriedAtStartup() {
        runBlocking {
            appState(active = OTHER).apply {
                wipeWhenUnlinked = true
                wipeInProgress = true
                presentDeviceUnlinked(UNLINKED)
            }
        }
        assertNull(wipeTarget)
        val state = appState(active = OTHER, unlinkedAtStart = true)
        state.wipeAccountsUnlinkedWhileAway()
        awaitMain { state.toast != null }
        assertEquals(UNLINKED, wipeTarget)
    }

    @Test
    fun aKeptAccountThatIsLinkedAgainIsWipedWhenItIsUnlinkedLater() {
        appState(active = UNLINKED, unlinkedAtStart = true).apply {
            wipeWhenUnlinked = true
            forgetRelinkedKeptAccounts(listOf(account(UNLINKED, unlinked = true), account(OTHER)))
            wipeAccountsUnlinkedWhileAway()
            forgetRelinkedKeptAccounts(listOf(account(UNLINKED), account(OTHER)))
        }
        assertNull(wipeTarget)
        val state = appState(active = UNLINKED, unlinkedAtStart = true)
        state.wipeAccountsUnlinkedWhileAway()
        awaitMain { state.toast != null }
        assertEquals(UNLINKED, wipeTarget)
    }

    @Test
    fun withTheSettingOffStartupLeavesAnAccountUnlinkedWhileTheAppWasClosed() {
        val state = appState(active = OTHER, unlinkedAtStart = true)
        state.wipeAccountsUnlinkedWhileAway()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(wipeTarget)
        assertTrue(state.accounts.any { it.label == UNLINKED })
        assertFalse(state.wipeInProgress)
    }

    @Test
    fun startupLooksForAccountsUnlinkedWhileTheAppWasClosedOnceTheAccountListIsLoaded() {
        val bootstrap = appModuleSource(APP_STATE_PATH).functionBody("bootstrapLocked")
        val loaded = bootstrap.indexOf("refreshAccountSnapshot")
        val sweep = bootstrap.indexOf("wipeAccountsUnlinkedWhileAway()")
        assertTrue("bootstrap must wipe accounts unlinked while away", sweep > loaded && loaded >= 0)
        assertTrue(
            "every account list read must forget kept accounts that are linked again",
            "forgetRelinkedKeptAccounts(refreshedAccounts)" in
                appModuleSource(APP_STATE_PATH).functionBody("refreshAccountSnapshot"),
        )
    }

    /**
     * Reconciling an accepted account list that omits a kept unlinked account preserves its safety marker and prevents
     * automatic wipe, while explicit Sign Out & Wipe removes the marker.
     */
    @Test
    fun listAbsenceReconciliationKeepsUnlinkedSafetyMarkerWhileExplicitWipeRemovesIt() =
        runBlocking {
            WorkManagerTestInitHelper.initializeTestWorkManager(context)
            val state = appState(active = OTHER, unlinkedAtStart = true)
            state.wipeWhenUnlinked = true
            state.preferences
                .edit()
                .putString("${ActionColorPreferences.PREFIX}$UNLINKED:dark", "1")
                .commit()
            assertTrue(UNLINKED in state.preferences.getStringSet("wipe_when_unlinked_kept_accounts", null).orEmpty())

            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(OTHER)), token)
            withTimeout(5_000) {
                while ("${ActionColorPreferences.PREFIX}$UNLINKED:dark" in state.preferences.all) delay(10)
            }
            state.removeKeptUnlinkedAccounts(AccountResidueMatch.absentFrom(listOf(account(OTHER))))
            assertTrue(
                "transient omission must preserve the kept-unlinked safety marker",
                UNLINKED in state.preferences.getStringSet("wipe_when_unlinked_kept_accounts", null).orEmpty(),
            )
            val reopened = appState(active = OTHER, unlinkedAtStart = true)
            reopened.wipeAccountsUnlinkedWhileAway()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("a kept account omitted from an earlier list must not be auto-wiped", wipeTarget)

            state.clearWipedAccountResidue(UNLINKED, wipedShareAccount = null, knownGroupIds = emptySet())
            assertFalse(
                "explicit Sign Out & Wipe removes the kept-unlinked marker",
                UNLINKED in state.preferences.getStringSet("wipe_when_unlinked_kept_accounts", null).orEmpty(),
            )
        }

    @Test
    fun aWipeThatThrowsAfterTheCopyLeftTheListCountsAsWipedWithUnfinishedCleanup() {
        fun outcome(
            failed: Boolean,
            wasListed: Boolean,
            isListed: Boolean,
        ) = unlinkedWipeOutcome(completion = null, failed = failed, wasListed = wasListed, isListed = isListed)
        assertEquals(UnlinkedWipe.WIPED_CLEANUP_UNFINISHED, outcome(failed = true, wasListed = true, isListed = false))
        assertEquals(UnlinkedWipe.KEPT, outcome(failed = true, wasListed = true, isListed = true))
        assertEquals(UnlinkedWipe.KEPT, outcome(failed = true, wasListed = false, isListed = false))
        assertEquals(UnlinkedWipe.KEPT, outcome(failed = false, wasListed = true, isListed = false))
    }

    private companion object {
        const val UNLINKED = "unlinked"
        const val OTHER = "other"
        const val PRIVACY_SCREEN_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/settings/DevicePrivacyScreen.kt"
        const val APP_STATE_PATH = "src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"
    }
}
