package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Regression coverage for cold-start contention with MDK's deferred group hydration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupUnreadHydrationCoverageTest {
    /** Bootstrap reaches Ready without the unread summary, and the first local frame publishes folded counts. */
    @Test
    fun unreadFoldPublishesAfterTheFirstLocalFrame() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = ApplicationProvider.getApplicationContext(),
                accounts =
                    listOf(
                        AccountSummaryFfi("self", "11".repeat(32), true, false, false, true, false),
                        AccountSummaryFfi("other", "22".repeat(32), true, false, false, true, false),
                    ),
                emitStartupNotification = false,
                localDisplayName = null,
                onUserProfile = { null },
                // Only the background account has an unread row, so only the roster fold can count it.
                onChatList = { ref ->
                    val unread = chatRow("aa".repeat(32)).copy(unreadCount = 3uL, hasUnread = true)
                    if (ref == "other") listOf(unread) else emptyList()
                },
            ).use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("bootstrap must not read the unread summary", 0, fixture.accountUnreadSummaryCalls.get())
                assertEquals(0uL, fixture.appState.confirmedUnreadCountForAccount("other"))
                fixture.runOnMainLooperPumping { fixture.appState.recordAccountSwitchLocalSnapshotRendered("self", 0) }
                fixture.runWithMainLooperPumping {
                    withTimeoutOrNull(5_000) {
                        while (fixture.appState.confirmedUnreadCountForAccount("other") == 0uL) delay(1)
                    }
                }
                assertEquals(3uL, fixture.appState.confirmedUnreadCountForAccount("other"))
            }
        }

    @Test
    fun bootstrapPublishesReadyOnlyAtTheLocalActivationBoundary() {
        val bootstrap = appStateSource().readText().functionBody("bootstrapLocked")
        val startup =
            mainSourceFile("state/AppStateBootstrapStartup.kt").readText().functionBody("activateStartupAccount")
        val activate = startup.indexOf("setActiveAccount(")
        val requireActivation = startup.indexOf("activated -> return", startIndex = activate)
        assertTrue("bootstrap must pass startup targets through activation", "activateStartupAccount(" in bootstrap)
        assertTrue("startup must select an account before publishing Ready", activate >= 0)
        val activation =
            appStateSource()
                .readText()
                .substringAfter("suspend fun setActiveAccount(", "")
                .substringBefore("private suspend fun activateAccountSession(")
        assertTrue("Ready belongs to the local activation callback", "phase = AppPhase.Ready" in activation)
        assertTrue(
            "bootstrap must require local activation or a mounted setup route before completing",
            requireActivation > activate && "accountSetup.controller != null ->" in startup,
        )
        assertFalse(
            "failed activation must never fall through to Ready",
            "if (phase == AppPhase.Bootstrapping)" in bootstrap,
        )
    }

    /** The deferred pass outlives any screen and drops a startup account snapshot that a newer list replaced. */
    @Test
    fun deferredUnreadPassRunsOnTheProcessScopeAndRejectsStaleSnapshots() {
        val recorder = appStateSource().readText().functionBody("startDeferredStartupUnreadRefresh")
        assertTrue("the deferred pass must run on a process-lifetime scope", "mutationsScope.launch" in recorder)
        assertTrue(
            "the deferred pass must reject stale account snapshots",
            "accountListLifetime.isCurrent" in recorder && "stillCurrent = accountListIsCurrent" in recorder,
        )
    }

    private fun appStateSource(): File = mainSourceFile("state/AppState.kt")
}
