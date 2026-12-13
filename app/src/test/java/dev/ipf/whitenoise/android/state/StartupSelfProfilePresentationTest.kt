package dev.ipf.whitenoise.android.state

import android.app.Application
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Exercises retained-account activation through the production local-read and publication path. */
@RunWith(RobolectricTestRunner::class)
class StartupSelfProfilePresentationTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** A reopened account publishes sanitized local identity before its activation callback. */
    @Test
    fun retainedProfileIsReadyAtActivationWithoutRosterOrNetworkReads() =
        runBlocking {
            val readOffMain = AtomicBoolean(false)
            fixture { id ->
                readOffMain.set(Looper.myLooper() != Looper.getMainLooper())
                profile(id)
            }.use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("Alice", fixture.appState.chatMemberTitleCached(SELF))
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
                assertTrue(readOffMain.get())
                assertEquals(0, fixture.memberProjectionCalls.get())
                assertEquals("Alice", fixture.appState.userProfileCached(SELF)?.displayName)
            }
        }

    /** Activation reads local rows even while its separate profile read is blocked. */
    @Test
    fun startupReadsChatRowsWhileWaitingForSelfProfile() =
        runBlocking {
            val profileStarted = CountDownLatch(1)
            val releaseProfile = CountDownLatch(1)
            val rowsRead = CountDownLatch(1)
            fixture(rememberedAccount = null, onRowsRead = rowsRead::countDown) { id ->
                profileStarted.countDown()
                check(releaseProfile.await(10, TimeUnit.SECONDS))
                profile(id)
            }.use { fixture ->
                val bootstrap = async { fixture.bootstrap() }
                try {
                    withTimeout(5_000) {
                        while (profileStarted.count > 0 || rowsRead.count > 0) yield()
                    }
                    assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                } finally {
                    releaseProfile.countDown()
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("Alice", fixture.appState.chatMemberTitleCached(SELF))
                assertEquals("self", fixture.appState.consumeAccountSwitchLocalSnapshot("self")?.accountRef)
            }
        }

    /** Failure of the separate chat-row projection cannot discard a successfully read self profile. */
    @Test
    fun failedChatRowReadStillPublishesTheRetainedProfile() =
        runBlocking {
            val rowReadFailed = CountDownLatch(1)
            fixture(failRows = true, rememberedAccount = null, onRowsRead = rowReadFailed::countDown) { id ->
                check(rowReadFailed.await(10, TimeUnit.SECONDS))
                profile(id)
            }.use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("Alice", fixture.appState.chatMemberTitleCached(SELF))
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
                assertNull(fixture.appState.consumeAccountSwitchLocalSnapshot("self"))
            }
        }

    /** A later real profile clear applies, while an absent local read preserves a useful seed. */
    @Test
    fun sameAccountRestorationPreservesTransientMissAndHonorsAuthoritativeRemoval() =
        runBlocking {
            val persisted = AtomicReference<UserProfileMetadataFfi?>(profile(SELF))
            fixture { persisted.get() }.use { fixture ->
                fixture.bootstrap()
                persisted.set(null)
                fixture.appState.setActiveAccount(
                    "self",
                    preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                )
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
                persisted.set(profile(SELF).copy(picture = null, displayName = "Updated"))
                fixture.appState.setActiveAccount(
                    "self",
                    preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                )
                assertNull(fixture.appState.avatarUrl(SELF))
                assertEquals("Updated", fixture.appState.chatMemberTitleCached(SELF))
            }
        }

    /** A later authoritative picture removal wins even when an older SQLite read finishes afterward. */
    @Test
    fun newerProfileUpdateWinsOverDelayedStartupRead() =
        runBlocking {
            val hold = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture { id ->
                    val captured = profile(id)
                    if (hold.get()) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    captured
                }
            try {
                fixture.bootstrap()
                hold.set(true)
                val pending =
                    async {
                        fixture.appState.setActiveAccount(
                            "self",
                            preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                        )
                    }
                withTimeout(3_000) { while (entered.count > 0) yield() }
                fixture.appState.applyAccountSwitchProfileSeed(
                    accountSwitchProfileSeed(SELF, profile(SELF).copy(displayName = "Updated", picture = null), null),
                )
                release.countDown()
                assertTrue(pending.await())
                assertEquals("Updated", fixture.appState.chatMemberTitleCached(SELF))
                assertNull(fixture.appState.avatarUrl(SELF))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A picker read started beside the chat rows must not resurrect an earlier profile picture. */
    @Test
    fun newerProfileUpdateWinsWhileInteractiveRowsArePending() {
        val snapshot =
            switchWhileRowsPending { app ->
                app.applyAccountSwitchProfileSeed(
                    accountSwitchProfileSeed(SELF, profile(SELF).copy(displayName = "Updated", picture = null), null),
                )
            }
        val seed = snapshot.profiles.single { it.accountIdHex == SELF }
        assertEquals("Updated", seed.displayName)
        assertNull(seed.avatarUrl)
    }

    /** A save invalidates the old projection even if the new metadata is still unavailable. */
    @Test
    fun invalidatedProfileIsNotRepublishedWhileInteractiveRowsArePending() {
        val snapshot = switchWhileRowsPending { app -> app.profiles.notifyProfilesChanged() }
        assertTrue(snapshot.profiles.none { it.accountIdHex == SELF })
    }

    /** Hold the destination rows until both local reads start, then mutate the source profile before publication. */
    private fun switchWhileRowsPending(changeProfile: (WhiteNoiseAppState) -> Unit): AccountSwitchLocalSnapshot =
        runBlocking {
            val hold = AtomicBoolean(false)
            val rows = CountDownLatch(1)
            val picker = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture(
                    onRowsRead = {
                        if (hold.get()) {
                            rows.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                    },
                ) { id ->
                    if (hold.get() && id == SELF) picker.countDown()
                    profile(id)
                }
            try {
                fixture.bootstrap()
                hold.set(true)
                val pending =
                    async {
                        fixture.appState.setActiveAccount(
                            "other",
                            preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
                        )
                    }
                withTimeout(3_000) { while (rows.count > 0 || picker.count > 0) yield() }
                changeProfile(fixture.appState)
                release.countDown()
                assertTrue(pending.await())
                val snapshot = checkNotNull(fixture.appState.consumeAccountSwitchLocalSnapshot("other"))
                assertNull(fixture.appState.avatarUrl(SELF))
                snapshot
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** Unknown local metadata yields an immediately usable fallback without roster enrichment. */
    @Test
    fun genuineLocalMissStillReachesReady() =
        runBlocking {
            fixture { null }.use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertNull(fixture.appState.avatarUrl(SELF))
                assertTrue(
                    fixture.appState
                        .consumeAccountSwitchLocalSnapshot("self")
                        ?.profiles
                        ?.isEmpty() == true,
                )
            }
        }

    /** A slow B read cannot replace the newer A activation or resurrect B's cached identity. */
    @Test
    fun delayedProfileCannotCrossRapidAccountReactivation() =
        runBlocking {
            val holdOther = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture { id ->
                    if (id == OTHER && holdOther.get()) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    profile(id)
                }
            try {
                fixture.bootstrap()
                holdOther.set(true)
                val old =
                    async {
                        fixture.appState.setActiveAccount(
                            "other",
                            preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                        )
                    }
                withTimeout(3_000) { while (entered.count > 0) yield() }
                assertTrue(
                    fixture.appState.setActiveAccount(
                        "self",
                        preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                    ),
                )
                release.countDown()
                assertFalse(old.await())
                assertEquals("self", fixture.appState.activeAccountRef)
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
                assertEquals("self", fixture.appState.consumeAccountSwitchLocalSnapshot("self")?.accountRef)
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** Cancellation while SQLite is still reading must not publish the target account or its seed. */
    @Test
    fun cancelledLocalReadNeverActivatesTheTarget() =
        runBlocking {
            val holdOther = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture { id ->
                    if (id == OTHER && holdOther.get()) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    profile(id)
                }
            try {
                fixture.bootstrap()
                holdOther.set(true)
                var activated = false
                val pending =
                    async {
                        fixture.appState.setActiveAccount(
                            "other",
                            preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                            onActivated = { activated = true },
                        )
                    }
                withTimeout(3_000) { while (entered.count > 0) yield() }
                pending.cancel()
                release.countDown()
                pending.join()
                assertFalse(activated)
                assertEquals("self", fixture.appState.activeAccountRef)
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A removed target cannot be resurrected by a local read that began before the account refresh. */
    @Test
    fun accountDeletionDuringReadRejectsActivation() =
        runBlocking {
            val accountSnapshot = mutableListOf(account("self", SELF), account("other", OTHER))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture(accountSnapshot = accountSnapshot) { id ->
                    if (id == OTHER) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    profile(id)
                }
            try {
                fixture.bootstrap()
                val pending =
                    async {
                        fixture.appState.setActiveAccount(
                            "other",
                            preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                        )
                    }
                withTimeout(3_000) { while (entered.count > 0) yield() }
                accountSnapshot.removeAll { it.label == "other" }
                fixture.appState.refreshAccounts()
                release.countDown()
                assertFalse(pending.await())
                assertEquals("self", fixture.appState.activeAccountRef)
                assertNull(fixture.appState.consumeAccountSwitchLocalSnapshot("other"))
                assertEquals(AVATAR, fixture.appState.avatarUrl(SELF))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A sign-out during the row read revokes the target before its snapshot can be staged. */
    @Test
    fun signOutWhileInteractiveRowsArePendingRejectsActivation() =
        runBlocking {
            val accounts = mutableListOf(account("self", SELF), account("other", OTHER))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val completed = AtomicBoolean(false)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = accounts,
                    initialActiveAccountRef = "self",
                    emitStartupNotification = false,
                    onUserProfile = ::profile,
                    onPresentedChatList = { label ->
                        if (label == "other") {
                            entered.countDown()
                            completed.set(release.await(5, TimeUnit.SECONDS))
                        }
                        emptyList()
                    },
                )
            try {
                fixture.bootstrap()
                val pending =
                    async {
                        fixture.appState.setActiveAccount(
                            "other",
                            preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
                        )
                    }
                withTimeout(3_000) { while (entered.count > 0) yield() }
                accounts[1] = accounts[1].copy(signedOut = true)
                fixture.appState.refreshAccounts()
                release.countDown()
                assertFalse(pending.await())
                assertTrue("the destination row read timed out", completed.get())
                assertEquals("self", fixture.appState.activeAccountRef)
                assertNull(fixture.appState.consumeAccountSwitchLocalSnapshot("other"))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** The target can load normally if its projection fails, without adopting the source snapshot. */
    @Test
    fun failedInteractiveProjectionPublishesWithoutASeed() =
        runBlocking {
            fixture(failRows = true) { profile(it) }.use { fixture ->
                fixture.bootstrap()
                val activated =
                    fixture.appState.setActiveAccount(
                        "other",
                        preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
                    )
                assertTrue(activated)
                assertEquals("other", fixture.appState.activeAccountRef)
                assertNull(fixture.appState.consumeAccountSwitchLocalSnapshot("other"))
            }
        }

    /** Supplies local-only profile reads; unsupported network calls cannot populate this fixture. */
    private fun fixture(
        failRows: Boolean = false,
        accountSnapshot: List<AccountSummaryFfi> = listOf(account("self", SELF), account("other", OTHER)),
        rememberedAccount: String? = accountSnapshot.firstOrNull()?.label.orEmpty(),
        onRowsRead: () -> Unit = {},
        read: (String) -> UserProfileMetadataFfi?,
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = accountSnapshot,
        initialActiveAccountRef = rememberedAccount,
        emitStartupNotification = false,
        localDisplayName = null,
        onUserProfile = read,
        onChatList = {
            onRowsRead()
            if (failRows) error("synthetic local row failure")
            emptyList()
        },
    )

    /** Stable synthetic account metadata avoids any dependency on personal accounts. */
    private fun account(
        label: String,
        id: String,
    ) = AccountSummaryFfi(label, id, true, false, false, true, false)

    /** A sanitizable persisted profile carries metadata only; avatar pixels are deliberately absent. */
    private fun profile(id: String) =
        UserProfileMetadataFfi(
            name = null,
            displayName = if (id == SELF) "Alice" else "Bob",
            about = null,
            picture = if (id == SELF) AVATAR else "https://profiles.example/bob.png",
            nip05 = null,
            lud16 = null,
        )

    private companion object {
        val SELF = "11".repeat(32)
        val OTHER = "22".repeat(32)
        const val AVATAR = "https://profiles.example/alice.png"
    }
}
