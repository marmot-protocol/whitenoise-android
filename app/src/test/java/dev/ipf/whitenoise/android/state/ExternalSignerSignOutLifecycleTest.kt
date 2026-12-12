package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.notifications.ProfileNotificationMode
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

/** #2132: follow MDK's structured local-cleanup verdict for external-signer sign-out, not the signing mode. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
internal class ExternalSignerSignOutLifecycleTest : ExternalSignerSignOutFixture() {
    private fun extraAccount(
        label: String,
        hexByte: String,
    ) = externalSignerAccount().copy(label = label, accountIdHex = hexByte.repeat(32))

    @Test
    fun callerCancellationKeepsNewerExplicitAccountAheadOfAutomaticSuccessor() =
        runBlocking {
            val explicitRef = "explicit-account"
            additionalAccounts = listOf(extraAccount(otherAccountRef, "dd"), extraAccount(explicitRef, "ee"))
            val state = appState(profileReader = { null })
            var explicit: Deferred<Boolean>? = null
            val logout = async(start = CoroutineStart.LAZY) { state.signOutActiveAccount() }
            beforeSignOutReply = {
                explicit = async(start = CoroutineStart.UNDISPATCHED) { state.setActiveAccount(explicitRef) }
                logout.cancel()
            }
            try {
                logout.start()
                logout.join()
                assertTrue(logout.isCancelled)
                assertTrue(checkNotNull(explicit).await())
                assertEquals(explicitRef, state.activeAccountRef)
                assertEquals(AppPhase.Ready, state.phase)
                assertTrue(state.accounts.first { it.label == accountRef }.signedOut)
            } finally {
                logout.cancel()
                logout.join()
                explicit?.cancel()
                explicit?.join()
            }
        }

    @Test
    fun staleSameRuntimeSetupRouteCannotMountAfterNewerPublicActivation() =
        runBlocking {
            additionalAccounts = listOf(extraAccount(otherAccountRef, "dd"))
            val state = appState(profileReader = { null })
            val epoch = state.runtimeGeneration
            val read = HeldNativeCall<OnboardingSnapshotFfi?>()
            setupSnapshotReply = read::hold
            val earlier = async { runCatching { state.setActiveAccount(accountRef) } }
            read.awaitEntered()
            setupSnapshotReply = null
            try {
                assertTrue(state.setActiveAccount(otherAccountRef))
            } finally {
                read.release(setupSnapshot().copy(accountIdHex = accountRef))
            }
            assertEquals(false, withTimeout(5_000) { earlier.await() }.getOrThrow())
            assertEquals(epoch, state.runtimeGeneration)
            assertEquals(otherAccountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertNull(state.accountSetup.controller)
        }

    @Test
    fun nativeCancellationAfterSignedOutCommitsAutomaticSuccessorBeforePropagation() =
        runBlocking {
            additionalAccounts = listOf(extraAccount(otherAccountRef, "dd"))
            signOutFailure = CancellationException("native reply cancelled")
            persistSignedOutBeforePartialFailure = true
            val state = appState(profileReader = { null })
            assertTrue(runCatching { state.signOutActiveAccount() }.exceptionOrNull() is CancellationException)
            assertEquals(otherAccountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertTrue(state.accounts.first { it.label == accountRef }.signedOut)
            assertEquals(listOf("disable", "signOut"), nativeCallOrder)
            assertEquals(0, nativePrivacyConfigCalls.get())
        }

    @Test
    fun explicitAccountQueuedDuringNativeSignOutWinsSuccessorAndBecomesReady() =
        runBlocking {
            val explicitRef = "explicit-account"
            additionalAccounts = listOf(extraAccount(otherAccountRef, "dd"), extraAccount(explicitRef, "ee"))
            val state = appState(profileReader = { null })
            var explicit: Deferred<Boolean>? = null
            beforeSignOutReply = {
                explicit = async(start = CoroutineStart.UNDISPATCHED) { state.setActiveAccount(explicitRef) }
            }
            try {
                assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
                assertTrue(checkNotNull(explicit).await())
                assertEquals(explicitRef, state.activeAccountRef)
                assertEquals(AppPhase.Ready, state.phase)
                assertTrue(state.accounts.first { it.label == accountRef }.signedOut)
                assertEquals(listOf("disable", "signOut"), nativeCallOrder.take(2))
            } finally {
                explicit?.cancel()
                explicit?.join()
            }
        }

    @Test
    fun successfulSignOutActivatesRetainedSuccessorInReadyPhase() =
        runBlocking {
            additionalAccounts = listOf(extraAccount(otherAccountRef, "dd"))
            val state = appState(profileReader = { null })
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertEquals(otherAccountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertEquals(listOf("disable", "signOut"), nativeCallOrder.take(2))
            assertTrue(state.accounts.first { it.label == accountRef }.signedOut)
        }

    @Test
    fun retainedCreationReceiptCannotQualifyOrActivateAfterPublicWipe() =
        runBlocking {
            val state = appState()
            createdIdentity = extraAccount("created", "cc")
            createdPolicyFailure = IOException("policy qualification unavailable")
            state.createIdentity()
            assertEquals(1, createdIdentityCalls.get())
            assertEquals(accountRef, state.activeAccountRef)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            createdPolicyFailure = null
            assertTrue(runCatching { state.createIdentity() }.exceptionOrNull() is CancellationException)
            assertEquals(1, createdIdentityCalls.get())
            assertNull(state.activeAccountRef)
        }

    @Test
    fun cancelledNativeSignOutRetainsAuthoritativeSignedOutCacheWhenRefreshFails() =
        runBlocking {
            val state = appState()
            signOutFailure = CancellationException("native completion reply cancelled")
            persistSignedOutBeforePartialFailure = true
            beforeListAccounts = { if (listAccountsCalls.get() > 0) error("later refresh unavailable") }
            assertTrue(runCatching { state.signOutActiveAccount() }.exceptionOrNull() is CancellationException)
            assertTrue(state.accounts.single().signedOut)
            assertNull(state.activeAccountRef)
            assertFalse(nativePushEnabled)
        }

    @Test
    fun staleSetupSnapshotCannotMountAfterPublicWipe() =
        runBlocking {
            assertStaleSetupCancelledAfterWipe(
                install = { read -> setupSnapshotReply = read::hold },
                clear = { setupSnapshotReply = null },
                releaseValue = setupSnapshot(),
            ) { it.accountSetup.routeIfPending(accountRef) }
        }

    @Test
    fun staleSetupRecoveryReadCannotMutateAfterPublicWipe() =
        runBlocking {
            assertStaleSetupCancelledAfterWipe(
                install = { read -> setupRecoveryReply = read::hold },
                clear = { setupRecoveryReply = null },
                releaseValue = true,
            ) { it.accountSetup.recover(accountRef) }
            assertEquals(0, setupRecoverCalls.get())
        }

    private suspend fun <T> CoroutineScope.assertStaleSetupCancelledAfterWipe(
        install: (HeldNativeCall<T>) -> Unit,
        clear: () -> Unit,
        releaseValue: T,
        action: suspend (WhiteNoiseAppState) -> Unit,
    ) {
        val state = appState()
        val read = HeldNativeCall<T>()
        install(read)
        val pending = async { runCatching { action(state) } }
        read.awaitEntered()
        clear()
        try {
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
        } finally {
            read.release(releaseValue)
        }
        assertTrue(withTimeout(5_000) { pending.await() }.exceptionOrNull() is CancellationException)
        assertNull(state.accountSetup.controller)
    }

    @Test
    fun successfulExternalSignerSignOutUsesTheNormalCompletionPath() =
        runBlocking {
            val appState = appState()
            retainContactPictures(appState)
            retainComposerExpansion(appState)
            assertEquals(SignOutCompletion.Complete, appState.signOutActiveAccount(deleteKeyPackages = true))
            assertEquals(1, signOutCalls.get())
            assertTrue(listAccountsCalls.get() > 0)
            assertNull(appState.composerExpansionStateRetention.preferenceFor(accountRef, groupId))
            val otherExpansion = appState.composerExpansionStateRetention.preferenceFor(otherAccountRef, groupId)
            assertEquals(composerExpansion, otherExpansion)
            assertNull(appState.activeAccountRef)
            assertContactPicturesRemovedOnlyForThisAccount(appState)
            assertTrue(appState.phase is AppPhase.Onboarding)
        }

    @Test
    fun failedProfileAlertCleanupStillCompletesSignOutAndRetriesOnRefresh() =
        runBlocking {
            val state = appState(profileCleanupFailureContext(throws = false))
            seedProfileAlertChoices(state)
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertNull(state.activeAccountRef)
            assertTrue(state.accounts.single().signedOut)
            assertTrue(state.phase is AppPhase.Onboarding)
            val mode = state.profileNotificationOverrides.get(accountRef, accountHex).mode
            assertEquals(ProfileNotificationMode.DEFAULT, mode)
        }

    @Test
    fun exceptionalProfileAlertCleanupStillCompletesWipeAndRefresh() =
        runBlocking {
            val state = appState(profileCleanupFailureContext(throws = true))
            seedProfileAlertChoices(state)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertEquals(1, wipeCalls.get())
            assertTrue(listAccountsCalls.get() > 0)
            assertNull(state.activeAccountRef)
            assertTrue(state.accounts.isEmpty())
            assertTrue(state.phase is AppPhase.Onboarding)
            val mode = state.profileNotificationOverrides.get(accountRef, accountHex).mode
            assertEquals(ProfileNotificationMode.DEFAULT, mode)
        }

    @Test
    fun unfinishedEngineTeardownKeepsTheExternalSignerSessionActive() =
        runBlocking {
            val incomplete = LocalCleanupReportFfi(completed = false, reason = "account worker still active")
            signOutOutcome = signOutOutcome.copy(localCleanup = incomplete)
            val appState = appState()
            retainComposerExpansion(appState)
            val phaseBefore = appState.phase
            val selectionBefore = appState.accountSession.handoff.capture()
            val completion = appState.signOutActiveAccount(deleteKeyPackages = true)
            assertEquals(SignOutCompletion.AccountCleanupIncomplete, completion)
            assertEquals(1, signOutCalls.get())
            assertEquals(1, listAccountsCalls.get())
            assertEquals(accountRef, appState.activeAccountRef)
            assertEquals(listOf(accountRef), appState.accounts.map { it.label })
            assertEquals(composerExpansion, appState.composerExpansionStateRetention.preferenceFor(accountRef, groupId))
            assertEquals(phaseBefore, appState.phase)
            assertFalse(
                "admitted cleanup retires older selections even when native teardown stays unfinished",
                appState.accountSession.handoff.isCurrent(selectionBefore),
            )
        }

    @Test
    fun transientEngineFailureRetainsTheActiveSessionUntilNativeSignOutIsConfirmed() =
        runBlocking {
            signOutFailure = RuntimeException("native command unavailable")
            val state = appState()
            markReady(state)
            retainComposerExpansion(state)
            retainContactPictures(state)
            assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())
            assertEquals(1, signOutCalls.get())
            assertEquals(accountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertFalse(state.accounts.single().signedOut)
            assertFalse(nativePushEnabled)
            assertEquals(listOf("disable", "signOut"), nativeCallOrder)
            assertTrue(state.contactPictureStore.reference(accountRef, "private-contact") != null)
            assertEquals(composerExpansion, state.composerExpansionStateRetention.preferenceFor(accountRef, groupId))
        }
}
