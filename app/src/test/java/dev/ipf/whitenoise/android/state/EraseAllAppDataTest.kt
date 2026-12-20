package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayFailureFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.copySensitiveToClipboard
import dev.ipf.whitenoise.android.ui.settings.RawKeyExportAuthentication
import dev.ipf.whitenoise.android.ui.settings.EraseResumeResult
import dev.ipf.whitenoise.android.ui.settings.launchEraseAllAppData
import dev.ipf.whitenoise.android.ui.settings.launchFinishEraseAllCleanup
import dev.ipf.whitenoise.android.ui.settings.requestEraseAllAppData
import dev.ipf.whitenoise.android.ui.settings.resumeEraseAllAppData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** #3661: wipe every account (active last), keep failed ones signed in, clear Android data last, require credential. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EraseAllAppDataTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val listed = mutableListOf(FIRST, ACTIVE, LAST)
    private val wiped = mutableListOf<String>()
    private val localCleanupFails = mutableSetOf<String>()
    private val relayCleanupFails = mutableSetOf<String>()
    private val failsAfterRemoval = mutableSetOf<String>()
    private var accountListFails = false
    private var accountListFailsAfterEveryWipe = false
    private var waitForNextAccountList: (() -> Unit)? = null
    private var state: WhiteNoiseAppState? = null
    private val markedDuringWipe = mutableListOf<Boolean>()

    private fun account(label: String) =
        AccountSummaryFfi(
            label = label,
            accountIdHex = String.format(Locale.ROOT, "%064x", label.hashCode().toUInt().toLong()),
            localSigning = true,
            externalSigning = false,
            // A saved, signed-out account keeps its keys and is erased like the rest.
            signedOut = label == LAST,
            running = true,
            unlinked = false,
        )

    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    val label = arguments?.firstOrNull() as String
                    wiped += label
                    markedDuringWipe += state?.eraseAllFinishing == true
                    val completed = label !in localCleanupFails
                    if (completed) listed -= label
                    check(label !in failsAfterRemoval) { "wipe failed after removal" }
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures =
                            if (label in relayCleanupFails) listOf(RelayFailureFfi("", "unavailable")) else emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = completed, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" -> {
                    check(!accountListFails) { "account list unavailable" }
                    check(!accountListFailsAfterEveryWipe || wiped.size < 3) { "account list unavailable" }
                    val accounts = listed.map(::account)
                    val wait = waitForNextAccountList
                    waitForNextAccountList = null
                    wait?.invoke()
                    accounts
                }
                "signInAccount" -> Unit
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> null
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "EraseAllAppDataMarmotFake"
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

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listed.map(::account),
            activeAccountRef = ACTIVE,
        ).also { state ->
            this.state = state
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(state, AppPhase.Ready)
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }

    /** Like Android's implementation, each commit updates memory and then reports that the disk write failed. */
    private fun SharedPreferences.withFailingDiskWrites(): SharedPreferences {
        val saved = this
        val editorType = SharedPreferences.Editor::class.java
        val preferencesType = SharedPreferences::class.java
        return Proxy.newProxyInstance(preferencesType.classLoader, arrayOf(preferencesType)) { _, method, args ->
            if (method.name != "edit") return@newProxyInstance method.invoke(saved, *args.orEmpty())
            val editor = saved.edit()
            Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { proxy, call, callArgs ->
                call.invoke(editor, *callArgs.orEmpty())
                when (call.name) {
                    "commit" -> false
                    "apply" -> Unit
                    else -> proxy
                }
            }
        } as SharedPreferences
    }

    /** Runs the main looper until [done], since the erase runs on the app's main-thread mutation scope. */
    private fun awaitMain(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "the erase did not finish" }
            Thread.sleep(2)
        }
    }

    /** Starts the erase as the confirmed flow does and waits for it, recording each Android clear it asks for. */
    private fun WhiteNoiseAppState.eraseAll(clears: MutableList<Unit> = mutableListOf()): MutableList<Unit> {
        launchEraseAllAppData(
            this,
            finish = {
                finishErasingDevice {
                    clears += Unit
                    DeviceEraseResult.Requested
                }
            },
        )
        awaitMain { !wipeInProgress }
        return clears
    }

    @Test
    fun everyAccountIsWipedWithTheActiveOneLastAndTheAppEndsAtOnboarding() {
        val state = appState()
        val clears = state.eraseAll()
        assertEquals(listOf(FIRST, LAST, ACTIVE), wiped)
        assertEquals("a process death mid-run still finishes the erase", listOf(true, true, true), markedDuringWipe)
        assertTrue(state.accounts.isEmpty())
        assertNull(state.activeAccountRef)
        assertEquals(AppPhase.Onboarding, state.phase)
        assertEquals("a clean erase clears Android's data once", 1, clears.size)
        assertNull(state.eraseAllAppData.outcome)
        assertFalse(state.eraseAllAppData.running)
    }

    @Test
    fun anAccountWhoseWipeFailsStaysSignedInAndIsReportedWithoutClearingAndroidData() {
        localCleanupFails += FIRST
        val state = appState()
        val clears = state.eraseAll()
        assertEquals(listOf(FIRST, LAST, ACTIVE), wiped)
        assertEquals(listOf(FIRST), state.accounts.map { it.label })
        assertEquals("the kept account opens, never a half-signed-in app", FIRST, state.activeAccountRef)
        assertEquals(AppPhase.Ready, state.phase)
        val outcome = state.eraseAllAppData.outcome!!
        assertEquals(listOf(FIRST), outcome.kept.map { it.label })
        assertFalse(outcome.everyAccountErased)
        assertTrue("Android's data stays while an account remains", clears.isEmpty())
        assertFalse(state.eraseAllFinishing)
    }

    @Test
    fun relayCleanupThatDidNotFinishIsReportedAndTheEraseStillFinishes() {
        relayCleanupFails += LAST
        val state = appState()
        val clears = state.eraseAll()
        assertTrue(state.accounts.isEmpty())
        val outcome = state.eraseAllAppData.outcome!!
        assertTrue(outcome.everyAccountErased)
        assertEquals(listOf(LAST), outcome.cleanupUnfinished.map { it.label })
        assertTrue("the outcome sheet clears Android's data when it closes", clears.isEmpty())
        assertTrue("the finishing mark stays until the user finishes", state.eraseAllFinishing)
    }

    /** A fresh app state must show the saved relay failures and wait for Finish erasing. */
    @Test
    fun startupRestoresTheRelayReportBeforeClearingDeviceData() {
        relayCleanupFails += LAST
        val beforeRestart = appState()
        val clears = beforeRestart.eraseAll()
        val report = beforeRestart.eraseAllAppData.outcome!!.cleanupUnfinished

        val restarted = appState()
        runBlocking { resumeEraseAllAppData(restarted, onlyWhenIdle = true) { error("the report needs confirmation") } }
        assertEquals(report, restarted.eraseAllAppData.outcome?.cleanupUnfinished)
        assertFalse(restarted.eraseAllAppData.cleanupFinishUnconfirmed)
        launchFinishEraseAllCleanup(restarted) {
            clears += Unit
            DeviceEraseResult.Requested
        }
        awaitMain { !restarted.eraseAllAppData.running }
        assertEquals(1, clears.size)
    }

    /** An interrupted or legacy run without an outcome cannot silently clear the device. */
    @Test
    fun startupAsksBeforeClearingWhenTheProcessDiedWithoutAReport() {
        val state = appState()
        assertTrue(state.markEraseAllFinishing())
        listed.clear()

        runBlocking { resumeEraseAllAppData(state, onlyWhenIdle = true) { error("the wipe result is unknown") } }
        assertTrue(state.eraseAllAppData.outcome?.everyAccountErased == true)
        assertTrue(state.eraseAllAppData.cleanupFinishUnconfirmed)
    }

    /** Android's JSON reader must not turn a damaged snapshot into permission to erase. */
    @Test
    fun startupAsksBeforeClearingWhenTheSavedSnapshotIsDamaged() {
        val state = appState()
        assertTrue(state.markEraseAllFinishing())
        val saved =
            state.preferences
                .edit()
                .putString(PENDING_ERASE_CLEANUP_KEY, "[]x")
                .commit()
        assertTrue(saved)
        listed.clear()

        runBlocking { resumeEraseAllAppData(state, onlyWhenIdle = true) { error("the wipe result is unknown") } }
        assertTrue(state.eraseAllAppData.outcome?.everyAccountErased == true)
        assertTrue(state.eraseAllAppData.cleanupFinishUnconfirmed)
    }

    /** A retry after a failed final list read must keep failures from accounts already removed. */
    @Test
    fun retryRetainsAnEarlierRelayFailureEvenIfTheNextWipeFindsNoAccounts() {
        val state = appState()
        relayCleanupFails += LAST
        accountListFailsAfterEveryWipe = true
        val clears = state.eraseAll()
        val report = state.eraseAllAppData.outcome!!.cleanupUnfinished
        assertEquals(listOf(LAST), report.map { it.label })

        state.eraseAll(clears)
        assertEquals(report, state.readPendingEraseCleanup()?.cleanupUnfinished)
        accountListFailsAfterEveryWipe = false
        state.eraseAll(clears)
        assertTrue(clears.isEmpty())
        assertEquals(report, state.eraseAllAppData.outcome?.cleanupUnfinished)
        assertEquals(report, state.readPendingEraseCleanup()?.cleanupUnfinished)
    }

    @Test
    fun startupFinishesACleanEraseDeferredWhileWaitingForWindowFocus() {
        val state = appState()
        launchEraseAllAppData(state, finish = {
            state.finishErasingDevice {
                clearAndroidAppData(context, hasWindowFocus = { false }) {
                    error("storage clear must wait for focus")
                }
            }
        })
        awaitMain { !state.wipeInProgress }
        assertTrue(state.eraseAllFinishing)
        assertTrue(state.readPendingEraseCleanup()?.everyAccountErased == true)
        assertNull(state.eraseAllAppData.outcome)

        var clears = 0
        val restarted = appState()
        val result =
            runBlocking {
                resumeEraseAllAppData(restarted, onlyWhenIdle = true) {
                    restarted.finishErasingDevice {
                        clearAndroidAppData(context, hasWindowFocus = { true }) {
                            clears++
                            true
                        }
                    }
                }
            }
        assertEquals(EraseResumeResult.Handled, result)
        assertEquals(1, clears)
        assertNull(restarted.eraseAllAppData.outcome)
    }

    @Test
    fun finishingAfterUnfinishedCleanupReadsTheAccountListAgain() {
        relayCleanupFails += LAST
        val state = appState()
        val clears = state.eraseAll()
        listed += "added after the run"
        launchFinishEraseAllCleanup(state) {
            clears += Unit
            DeviceEraseResult.Requested
        }
        awaitMain { !state.eraseAllAppData.running }
        assertTrue("an account added after the run is never cleared", clears.isEmpty())
        assertFalse(state.eraseAllFinishing)
        assertNull(state.eraseAllAppData.outcome)
    }

    /** A wipe can remove the active account and throw before the host moves to onboarding. */
    @Test
    fun finishingAfterTheLastWipeThrowsStillClearsAndroidDataInReady() {
        failsAfterRemoval += ACTIVE
        val state = appState()
        val clears = state.eraseAll()
        assertEquals(AppPhase.Ready, state.phase)
        assertTrue(listed.isEmpty())
        val unfinished = state.eraseAllAppData.outcome!!.cleanupUnfinished
        assertEquals(listOf(ACTIVE), unfinished.map { it.label })
        launchFinishEraseAllCleanup(state) {
            clears += Unit
            DeviceEraseResult.Requested
        }
        awaitMain { !state.eraseAllAppData.running }
        assertEquals(1, clears.size)
        assertNull(state.eraseAllAppData.outcome)
        runBlocking { resumeEraseAllAppData(state) { error("the clear is already requested") } }
    }

    /** The report stays available to retry if Finish cannot confirm that no accounts remain. */
    @Test
    fun anUnreadableFinishKeepsTheCleanupReportAndCanBeRetried() {
        relayCleanupFails += LAST
        val state = appState()
        val clears = state.eraseAll()
        val outcome = state.eraseAllAppData.outcome
        accountListFails = true
        launchFinishEraseAllCleanup(state) { error("a failed account read never clears Android data") }
        awaitMain { !state.eraseAllAppData.running }
        assertEquals(outcome, state.eraseAllAppData.outcome)
        assertTrue(state.eraseAllFinishing)
        assertTrue(state.eraseAllAppData.cleanupFinishUnconfirmed)
        accountListFails = false
        launchFinishEraseAllCleanup(state) {
            clears += Unit
            DeviceEraseResult.Requested
        }
        awaitMain { !state.eraseAllAppData.running }
        assertEquals(1, clears.size)
        assertNull(state.eraseAllAppData.outcome)
    }

    @Test
    fun finishDeferredForFocusKeepsTheCleanupReportWithoutAnError() {
        relayCleanupFails += LAST
        val state = appState()
        state.eraseAll()
        val outcome = state.eraseAllAppData.outcome
        assertTrue(outcome?.everyAccountErased == true)

        launchFinishEraseAllCleanup(state) { state.finishErasingDevice { DeviceEraseResult.AwaitingWindow } }
        awaitMain { !state.eraseAllAppData.running }

        assertEquals(outcome, state.eraseAllAppData.outcome)
        assertTrue(state.eraseAllFinishing)
        assertFalse(state.eraseAllAppData.cleanupFinishUnconfirmed)
    }

    @Test
    fun anAccountRemovedByAWipeThatThrewIsReportedAsUnfinishedCleanup() {
        failsAfterRemoval += LAST
        val state = appState()
        val clears = state.eraseAll()
        assertTrue(state.accounts.isEmpty())
        val outcome = state.eraseAllAppData.outcome!!
        assertTrue(outcome.everyAccountErased)
        assertEquals(listOf(LAST), outcome.cleanupUnfinished.map { it.label })
        assertTrue("an unconfirmed cleanup is shown before Android's data is cleared", clears.isEmpty())
    }

    @Test
    fun anUnreadableFinalAccountListKeepsTheMarkForTheNextLaunch() {
        accountListFailsAfterEveryWipe = true
        val state = appState()
        val clears = state.eraseAll()
        assertEquals(listOf(FIRST, LAST, ACTIVE), wiped)
        val outcome = state.eraseAllAppData.outcome!!
        assertNull(outcome.accountsRemain)
        assertTrue(outcome.kept.isEmpty())
        assertFalse("an unconfirmed run never clears Android's data at once", outcome.everyAccountErased)
        assertTrue(clears.isEmpty())
        assertTrue("the mark survives until the list is read again", state.eraseAllFinishing)

        // Closing the sheet reads the list again at once, before the user can set up a new account.
        accountListFailsAfterEveryWipe = false
        state.eraseAllAppData.outcome = null
        assertEquals(AppPhase.Onboarding, state.phase)
        runBlocking {
            resumeEraseAllAppData(state) {
                clears += Unit
                DeviceEraseResult.Requested
            }
        }
        assertEquals("a confirmed empty list finishes the erase", 1, clears.size)
    }

    @Test
    fun anAccountCommandWaitsUntilTheResumedEraseHasCleared() {
        accountListFailsAfterEveryWipe = true
        val state = appState()
        state.eraseAll()
        accountListFailsAfterEveryWipe = false
        state.eraseAllAppData.outcome = null
        var signupRanBeforeClear: Boolean? = null
        runBlocking {
            resumeEraseAllAppData(state) {
                // A signup queued now must not create its account before Android's data is cleared.
                val waiting = runBlocking { withTimeoutOrNull(200) { state.withAccountLifetime { true } } }
                signupRanBeforeClear = waiting ?: false
                DeviceEraseResult.Requested
            }
        }
        assertEquals(false, signupRanBeforeClear)
    }

    @Test
    fun aPendingMarkIsDroppedOnceAnAccountIsSignedIn() {
        val state = appState()
        assertTrue(state.markEraseAllFinishing())
        runBlocking { resumeEraseAllAppData(state) { error("an account is signed in") } }
        assertFalse(state.eraseAllFinishing)
    }

    @Test
    fun startupDoesNotDropTheFinishingMarkClaimedByANewErase() {
        val state = appState()
        assertTrue(state.markEraseAllFinishing())
        val readingAtStartup = CompletableDeferred<Unit>()
        val finishStartupRead = CountDownLatch(1)
        waitForNextAccountList = {
            // The synchronous binding runs on the app's IO dispatcher.
            readingAtStartup.complete(Unit)
            check(finishStartupRead.await(10, TimeUnit.SECONDS)) { "the startup read was not released" }
        }
        val clears = mutableListOf<Unit>()
        runBlocking {
            withTimeout(10_000) {
                val startup =
                    launch {
                        resumeEraseAllAppData(state, onlyWhenIdle = true) { error("startup found signed-in accounts") }
                    }
                readingAtStartup.await()
                launchEraseAllAppData(
                    state,
                    finish = {
                        clears += Unit
                        DeviceEraseResult.Requested
                    },
                )
                finishStartupRead.countDown()
                startup.join()
            }
        }
        awaitMain { !state.eraseAllAppData.running }
        assertEquals(listOf(true, true, true), markedDuringWipe)
        assertEquals(1, clears.size)
    }

    @Test
    fun anUnreadableAccountListWipesNothing() {
        accountListFails = true
        val state = appState()
        val clears = state.eraseAll()
        assertTrue(wiped.isEmpty())
        assertTrue(clears.isEmpty())
        assertFalse(state.eraseAllFinishing)
        assertEquals(R.string.toast_couldnt_erase_all_app_data, (state.toast?.title as? AppText.Resource)?.resId)
        assertEquals(ACTIVE, state.activeAccountRef)
    }

    @Test
    fun anUnreadableRetryKeepsThePendingMarkAndPriorReport() {
        accountListFailsAfterEveryWipe = true
        val state = appState()
        val clears = state.eraseAll()
        val previousReport = state.eraseAllAppData.outcome
        accountListFails = true
        state.eraseAll(clears)
        assertTrue(state.eraseAllFinishing)
        assertEquals(previousReport, state.eraseAllAppData.outcome)
        assertEquals(listOf(FIRST, LAST, ACTIVE), wiped)
        assertTrue(clears.isEmpty())
        accountListFails = false
        accountListFailsAfterEveryWipe = false
        state.eraseAllAppData.outcome = null
        runBlocking {
            resumeEraseAllAppData(state) {
                clears += Unit
                DeviceEraseResult.Requested
            }
        }
        assertEquals(1, clears.size)
    }

    @Test
    fun aRetryErasesTheAccountThatWasKept() {
        localCleanupFails += FIRST
        val state = appState()
        state.eraseAll()
        localCleanupFails.clear()
        state.eraseAllAppData.outcome = null
        val clears = state.eraseAll()
        assertTrue(state.accounts.isEmpty())
        assertEquals(AppPhase.Onboarding, state.phase)
        assertEquals(1, clears.size)
    }

    @Test
    fun aRetryTheWipeGuardRefusesKeepsTheReport() {
        localCleanupFails += FIRST
        val state = appState()
        state.eraseAll()
        val report = state.eraseAllAppData.outcome!!
        state.wipeInProgress = true
        launchEraseAllAppData(state, finish = { error("a refused retry never finishes") })
        assertEquals(report, state.eraseAllAppData.outcome)
        assertEquals(listOf(FIRST, LAST, ACTIVE), wiped)
    }

    @Test
    fun aFinishingMarkThatCannotBeSavedStartsNoWipe() {
        localCleanupFails += FIRST
        val state = appState()
        state.eraseAll()
        val report = state.eraseAllAppData.outcome!!
        wiped.clear()
        launchEraseAllAppData(state, finish = { error("nothing to finish") }, mark = { false })
        assertTrue(wiped.isEmpty())
        assertFalse(state.wipeInProgress)
        assertEquals("the kept-accounts report stays for a retry", report, state.eraseAllAppData.outcome)
        assertEquals(R.string.toast_couldnt_erase_all_app_data, (state.toast?.title as? AppText.Resource)?.resId)
    }

    @Test
    fun aMarkWhoseDiskWriteFailsIsNotLeftInMemoryForALaterWrite() {
        val state = appState()
        val saved = state.preferences
        val failingDisk = saved.withFailingDiskWrites()
        assertFalse(failingDisk.commitEraseAllFinishingMark())
        assertFalse(state.eraseAllFinishing)
        saved.edit().putBoolean("unrelated", true).commit()
        assertFalse("a later write, such as Sign Out & Wipe, must not save the mark", state.eraseAllFinishing)
        assertTrue(saved.commitEraseAllFinishingMark())
        assertTrue(state.eraseAllFinishing)
    }

    @Test
    fun aMarkFoundAtLaunchFinishesOnlyWhenMdkListsNoAccount() {
        val state = appState()
        val left = { runBlocking { state.accountsLeftAfterErase() } }
        assertEquals("a saved account at onboarding keeps Android's data", true, left())
        listed.clear()
        assertEquals(false, left())
        accountListFails = true
        assertNull(left())
    }

    @Test
    fun aRefusedAndroidClearIsReportedAndDropsTheFinishingMark() {
        val state = appState()
        launchEraseAllAppData(state, finish = { state.finishErasingDevice { DeviceEraseResult.Refused } })
        awaitMain { !state.wipeInProgress }
        assertTrue(state.accounts.isEmpty())
        assertFalse(state.eraseAllFinishing)
        assertEquals(R.string.toast_couldnt_clear_app_data, (state.toast?.title as? AppText.Resource)?.resId)
    }

    @Test
    fun withDeviceAuthenticationRequiredNothingStartsUntilTheCredentialIsAccepted() {
        var pending: (() -> Unit)? = null
        val challenge = RawKeyExportAuthentication { onAuthenticated -> pending = onAuthenticated }
        var launches = 0
        requestEraseAllAppData(needsAuthentication = true, challenge = challenge) { launches++ }
        assertEquals("a cancelled or refused check never calls back", 0, launches)
        pending!!.invoke()
        assertEquals(1, launches)
    }

    @Test
    fun withoutDeviceAuthenticationTheConfirmedEraseStartsAtOnce() {
        val challenge = RawKeyExportAuthentication { error("no challenge without device authentication") }
        var launches = 0
        requestEraseAllAppData(needsAuthentication = false, challenge = challenge) { launches++ }
        assertEquals(1, launches)
    }

    @Test
    fun theAndroidClearRemovesClipboardNotificationsChannelsAndShortcutsBeforeClearingStorage() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        copySensitiveToClipboard(context, "Private key", "nsec1testsecret")
        assertTrue(clipboard.hasPrimaryClip())
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_DEFAULT),
        )
        notifications.notify(
            1,
            NotificationCompat
                .Builder(context, "messages")
                .setSmallIcon(R.drawable.ic_delete)
                .build(),
        )
        ShortcutManagerCompat.pushDynamicShortcut(
            context,
            ShortcutInfoCompat
                .Builder(context, "chat")
                .setShortLabel("Chat")
                .setIntent(Intent(Intent.ACTION_VIEW).setPackage(context.packageName))
                .build(),
        )
        var storageCleared = false
        val accepted =
            clearAndroidAppData(context, hasWindowFocus = { true }) {
                assertFalse(clipboard.hasPrimaryClip())
                assertTrue(shadowOf(notifications).allNotifications.isEmpty())
                assertTrue(notifications.notificationChannels.isEmpty())
                assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())
                storageCleared = true
                true
            }
        assertEquals(DeviceEraseResult.Requested, accepted)
        assertTrue(storageCleared)
    }

    /** Erase all app data clears owned sensitive copies and leaves an unmarked public or third-party clip alone. */
    @Test
    fun theAndroidClearLeavesUnmarkedClipboardUntouched() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Public key", "npub1publickeyexample"))
        var storageCleared = false
        val accepted =
            clearAndroidAppData(context, hasWindowFocus = { true }) {
                assertEquals(
                    "npub1publickeyexample",
                    clipboard.primaryClip
                        ?.getItemAt(0)
                        ?.text
                        ?.toString(),
                )
                storageCleared = true
                true
            }
        assertEquals(DeviceEraseResult.Requested, accepted)
        assertTrue(storageCleared)
    }

    @Test
    fun theFinishingMarkIsKeptOnlyWhileAndroidMayStillClear() {
        val state = appState()
        assertTrue(state.markEraseAllFinishing())
        assertEquals(DeviceEraseResult.Refused, state.finishErasingDevice { DeviceEraseResult.Refused })
        assertFalse(state.eraseAllFinishing)
        assertTrue(state.markEraseAllFinishing())
        assertEquals(DeviceEraseResult.Requested, state.finishErasingDevice { DeviceEraseResult.Requested })
        assertTrue(state.eraseAllFinishing)
        state.forgetEraseAllFinishing()
        assertFalse(state.eraseAllFinishing)
    }

    private companion object {
        const val FIRST = "first"
        const val ACTIVE = "active"
        const val LAST = "last"
    }
}
