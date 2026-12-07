package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.functionBody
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
            val fixture =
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
                )
            try {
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
            } finally {
                fixture.close()
            }
        }

    @Test
    fun bootstrapPublishesReadyOnlyAtTheLocalActivationBoundary() {
        val bootstrap = appStateSource().readText().functionBody("bootstrapLocked")
        val activate = bootstrap.indexOf("setActiveAccount(")
        val ready = bootstrap.indexOf("onActivated = { phase = AppPhase.Ready }", startIndex = activate)
        val requireActivation =
            bootstrap.indexOf("check(activated || accountSetup.controller != null)", startIndex = ready)

        assertTrue("bootstrap must select an account before publishing Ready", activate >= 0)
        assertTrue("Ready must be published from the account's local activation callback", ready > activate)
        assertTrue(
            "bootstrap must require local activation or a mounted setup route before completing",
            requireActivation > ready,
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

    private fun appStateSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        ).firstOrNull(File::exists) ?: error("Missing AppState.kt source file")
}
