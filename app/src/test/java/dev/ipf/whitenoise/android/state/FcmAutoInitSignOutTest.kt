package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.coveredUnreadableFcmWipeRecords
import dev.ipf.whitenoise.android.notifications.pendingFcmTokenDelete
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** #4081: removing the last signed-in account turns auto-init off; an in-flight selection cannot undo it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
internal class FcmAutoInitSignOutTest : ExternalSignerSignOutFixture() {
    /** The only account signs out while the refreshed list still holds its signed-out entry. */
    @Test
    fun signingOutTheLastAccountTurnsAutoInitOff() =
        runMainLooperTest {
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertTrue("the signed-out entry must remain listed", engineSignedOut)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertTrue("sign-out must never enable auto-init", true !in platform.autoInitWrites)
        }

    /** A selection in flight when the last signer is wiped cannot re-enable auto-init, read or keep a token. */
    @Test
    fun selectionResumedAfterLastSignerWipeLeavesAutoInitOffWithoutToken() =
        runMainLooperTest {
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = AtomicInteger()
            val store = PushTokenStore.create(context)
            val state =
                appState(
                    pushTokenStore = store,
                    nativePushFallbackPlatform = platform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = {
                        tokenReads.incrementAndGet()
                        "late-token"
                    },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val delivery = state.notificationDelivery
            val selectionOwner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                ) { "the signed-in signer must own delivery before the wipe" }
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            platform.autoInitWrites.clear()
            tokenReads.set(0)
            // Positive control: push storage is ready, so only the ownership fence can stop the token read.
            assertTrue(store.registrationAllowed())
            assertFalse(delivery.selectFcmDelivery(selectionOwner))
            val writes = platform.autoInitWrites.toList()
            assertTrue("a wiped owner must not turn auto-init on: $writes", true !in writes)
            assertEquals(0, tokenReads.get())
            assertNull(store.lastToken())
        }

    /** A last-signer wipe during a selection's token read finishes without waiting, auto-init off, token dropped. */
    @Test
    fun wipeDuringSelectionTokenReadLeavesAutoInitOffWithoutToken() =
        runMainLooperTest {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context)
            lateinit var state: WhiteNoiseAppState
            val wiped = AtomicBoolean(false)
            state =
                appState(
                    pushTokenStore = store,
                    nativePushFallbackPlatform = platform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = {
                        // The wipe must not need the lock the selection holds around its owner checks.
                        val completion = withTimeout(WIPE_TIMEOUT_MILLIS) { state.signOutAndWipeActiveAccount() }
                        wiped.set(checkNotNull(completion).native.localCleanup.completed)
                        "token-read-across-wipe"
                    },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val delivery = state.notificationDelivery
            val selectionOwner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                )
            assertTrue(store.registrationAllowed())
            assertFalse(delivery.selectFcmDelivery(selectionOwner))
            assertTrue("the wipe must complete during the token read", wiped.get())
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertNull(store.lastToken())
        }

    /** A sign-out failing after its native-push disable commits leaves auto-init already off. */
    @Test
    fun incompleteSignOutAfterNativeDisableTurnsAutoInitOff() =
        runMainLooperTest {
            signOutOutcome =
                signOutOutcome.copy(localCleanup = dev.ipf.marmotkit.LocalCleanupReportFfi(false, "report cleanup"))
            listAccountsFailure = java.io.IOException("readback unavailable")
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())
            assertEquals(accountRef, state.activeAccountRef)
            assertFalse(nativePushEnabled)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertTrue(true !in platform.autoInitWrites)
        }

    /** Signing out while another signed-in account still uses Push never turns auto-init off. */
    @Test
    fun signOutWithAnotherPushAccountKeepsAutoInit() =
        runMainLooperTest {
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            additionalNativePush[otherAccountRef] = true
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertEquals(otherAccountRef, state.activeAccountRef)
            val writes = platform.autoInitWrites.toList()
            assertFalse("a remaining Push account must keep auto-init: $writes", false in writes)
        }

    /** A wipe cancelled right after its native commit still turns auto-init off and owes FCM token deletion. */
    @Test
    fun wipeCancelledAfterItsNativeCommitTurnsAutoInitOff() =
        runMainLooperTest {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context)
            store.setToken("cancelled-wipe-token")
            val state = appState(pushTokenStore = store, nativePushFallbackPlatform = platform)
            lateinit var wipe: Job
            beforeWipeReply = { wipe.cancel() }
            wipe = launch { state.signOutAndWipeActiveAccount() }
            wipe.join()
            assertTrue("the native wipe must commit before the cancellation", engineWiped)
            assertTrue("the wipe must end cancelled", wipe.isCancelled)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertTrue("FCM deletion must stay owed after cancellation at commit", store.pendingFcmTokenDelete())
            assertNull("cached token must be dropped once deletion is owed", store.lastToken())
        }

    /** Wiping the only Push account turns auto-init off even while a signer on local delivery remains. */
    @Test
    fun wipingTheOnlyPushAccountBesideALocalSignerTurnsAutoInitOff() =
        runMainLooperTest {
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            additionalNativePush[otherAccountRef] = false
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertTrue("a signer must survive the wipe", state.accounts.any { it.label == otherAccountRef })
            assertEquals(false, platform.autoInitWrites.lastOrNull())
        }

    /** Wiping one Push account while another signer still uses Push never turns auto-init off. */
    @Test
    fun wipeWithAnotherPushAccountKeepsAutoInit() =
        runMainLooperTest {
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            additionalNativePush[otherAccountRef] = true
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            val writes = platform.autoInitWrites.toList()
            assertFalse("a remaining Push account must keep auto-init: $writes", false in writes)
        }

    /** A wipe whose account list cannot be read afterwards leaves a durable registration sync to settle auto-init. */
    @Test
    fun wipeWithUnreadableAccountsAfterwardsRecordsPendingSync() =
        runMainLooperTest {
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            val store = PushTokenStore.create(context)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state =
                appState(pushTokenStore = store, profileReader = { null }, nativePushFallbackPlatform = platform)
            store.clearPendingNativePushRegistrationSync()
            beforeWipeReply = { listAccountsFailure = java.io.IOException("account list unavailable") }
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertTrue("the next sync must settle auto-init", store.nativePushRegistrationSyncPending())
            assertTrue("an unread demand never turns auto-init on", true !in platform.autoInitWrites)
        }

    /** A remaining signed-in signer keeps auto-init and the token for the next sync to decide. */
    @Test
    fun remainingSignedInSignerLeavesAutoInit() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(nativePushFallbackPlatform = platform)
            val remaining =
                listOf(
                    externalSignerAccount(signedOut = true),
                    externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "b".repeat(64)),
                )
            state.notificationDelivery.settleFcmAfterSignOut(nextActiveRef = null, remaining = remaining)
            assertTrue(platform.autoInitWrites.isEmpty())
            assertEquals(0, platform.fcmTokenDeletes.get())
        }

    /** Online last-account wipe disables auto-init first, then deletes the FCM token and clears the marker (#5129). */
    @Test
    fun onlineLastAccountWipeDeletesFcmTokenAfterDisablingAutoInit() =
        runMainLooperTest {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context)
            store.setToken("old-account-token")
            val state = appState(pushTokenStore = store, nativePushFallbackPlatform = platform)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertNull(store.lastToken())
            assertFalse(store.pendingFcmTokenDelete())
            assertEquals(1, platform.fcmTokenDeletes.get())
            val autoInitOffIndex = platform.fcmLifecycleEvents.indexOf("autoInit:false")
            val deleteIndex = platform.fcmLifecycleEvents.indexOf("deleteToken:true")
            assertTrue(
                "auto-init must turn off before deleteToken runs: ${platform.fcmLifecycleEvents}",
                autoInitOffIndex in 0 until deleteIndex,
            )
        }

    /** Offline last-account wipe persists pending deletion across restarts and blocks token reads until deleted. */
    @Test
    fun offlineLastAccountWipeCompletesPendingDeleteBeforeNewAccountReadsToken() =
        runMainLooperTest {
            val offlinePlatform = RecordingNativePushFallbackPlatform(context).apply { failFcmTokenDeletes = true }
            val store = PushTokenStore.create(context)
            store.setToken("wiped-account-token")
            val wipedState = appState(pushTokenStore = store, nativePushFallbackPlatform = offlinePlatform)
            assertTrue(checkNotNull(wipedState.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertNull(store.lastToken())
            assertTrue("offline deleteToken failure must persist the marker", store.pendingFcmTokenDelete())
            assertEquals(1, offlinePlatform.fcmTokenDeletes.get())

            // Simulate process restart and a fresh account attempting to acquire an FCM token while still offline.
            val restartedPlatform = RecordingNativePushFallbackPlatform(context).apply { failFcmTokenDeletes = true }
            val tokenReads = AtomicInteger()
            val restartedStore = PushTokenStore.create(context)
            assertTrue("pending delete marker must survive reload", restartedStore.pendingFcmTokenDelete())
            val newAccountState =
                appState(
                    pushTokenStore = restartedStore,
                    nativePushFallbackPlatform = restartedPlatform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = {
                        restartedPlatform.fcmLifecycleEvents += "readToken"
                        tokenReads.incrementAndGet()
                        "fresh-account-token"
                    },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val delivery = newAccountState.notificationDelivery
            val owner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                )
            assertNull("offline pending deletion must block token reads", delivery.fetchFcmTokenForOwner(owner))
            assertEquals(0, tokenReads.get())
            assertTrue(restartedStore.pendingFcmTokenDelete())

            // Once back online, pending deletion completes before reading and storing the new token.
            restartedPlatform.failFcmTokenDeletes = false
            restartedPlatform.fcmLifecycleEvents.clear()
            assertEquals("fresh-account-token", delivery.fetchFcmTokenForOwner(owner))
            assertEquals(1, tokenReads.get())
            assertFalse(restartedStore.pendingFcmTokenDelete())
            assertEquals("fresh-account-token", restartedStore.lastToken())
            assertEquals(listOf("deleteToken:true", "readToken"), restartedPlatform.fcmLifecycleEvents)
        }

    /** Process stop right after native wipe reconciles the wipe journal before admitting any token read (#5129). */
    @Test
    fun processStopAfterNativeCommitReconcilesWipeJournalBeforeTokenRead() =
        runBlocking {
            val store = PushTokenStore.create(context)
            store.setToken("old-wiped-token")
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = AtomicInteger()
            val state =
                appState(
                    pushTokenStore = store,
                    nativePushFallbackPlatform = platform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = {
                        platform.fcmLifecycleEvents += "readToken"
                        tokenReads.incrementAndGet()
                        "fresh-after-crash-token"
                    },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup("wiped-account", null, fcmTokenDelete = true)))
            assertFalse(store.pendingFcmTokenDelete())
            val delivery = state.notificationDelivery
            val owner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                )

            // Unreadable authoritative account list must fail closed and refuse token reads.
            listAccountsFailure = java.io.IOException("account list unavailable")
            assertNull(delivery.fetchFcmTokenForOwner(owner))
            assertEquals(0, tokenReads.get())

            // Once authoritative list confirms wiped-account is absent, deletion drains before reading.
            listAccountsFailure = null
            assertEquals("fresh-after-crash-token", delivery.fetchFcmTokenForOwner(owner))
            assertEquals(1, tokenReads.get())
            assertFalse(store.pendingFcmTokenDelete())
            assertEquals(false, state.readAccountWipeCleanup { pendingFor("wiped-account") }?.fcmTokenDelete)
            assertEquals(listOf("deleteToken:true", "readToken"), platform.fcmLifecycleEvents)
        }

    /** Unconfirmed wipe journal for a still-present account disarms without deleting its live FCM token (#5129). */
    @Test
    fun processStopBeforeNativeCommitDisarmsJournalWithoutDeletingLiveToken() =
        runBlocking {
            val store = PushTokenStore.create(context)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state =
                appState(
                    pushTokenStore = store,
                    nativePushFallbackPlatform = platform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = { "live-account-token" },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(accountRef, null, fcmTokenDelete = true)))
            val delivery = state.notificationDelivery
            val owner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                )
            assertEquals("live-account-token", delivery.fetchFcmTokenForOwner(owner))
            assertEquals(0, platform.fcmTokenDeletes.get())
            assertEquals(false, state.readAccountWipeCleanup { pendingFor(accountRef) }?.fcmTokenDelete)
        }

    /**
     * An unreadable wipe-journal record persists a token deletion obligation: failed deletion blocks token reads,
     * and a successful retry restores Push while retaining the damaged record for private-data cleanup (#5129).
     */
    @Test
    fun unreadableWipeJournalBlocksWhenDeleteFailsAndRestoresPushAfterDeleteSucceeds() =
        runBlocking {
            val store = PushTokenStore.create(context)
            store.setToken("old-wiped-token")
            val platform = RecordingNativePushFallbackPlatform(context).apply { failFcmTokenDeletes = true }
            val tokenReads = AtomicInteger()
            val state =
                appState(
                    pushTokenStore = store,
                    nativePushFallbackPlatform = platform,
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = {
                        platform.fcmLifecycleEvents += "readToken"
                        tokenReads.incrementAndGet()
                        "fresh-after-recovery-token"
                    },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            val journalDir = context.noBackupFilesDir.resolve("account-wipe-cleanup")
            assertTrue(journalDir.isDirectory || journalDir.mkdirs())
            val corruptFile = journalDir.resolve("corrupt-wiped-account.json").apply { writeText("{not-valid-json") }
            val delivery = state.notificationDelivery
            val owner =
                checkNotNull(
                    delivery.captureNotificationDeliveryModeOwner(delivery.notificationDeliveryModeIntent.capture()),
                )

            // Failed deletion persists the obligation, blocks token reads, and leaves the record uncovered.
            assertNull(delivery.fetchFcmTokenForOwner(owner))
            assertTrue(store.pendingFcmTokenDelete())
            assertTrue(store.coveredUnreadableFcmWipeRecords().isEmpty())
            assertTrue(corruptFile.isFile)
            assertEquals(0, tokenReads.get())
            assertEquals(1, platform.fcmTokenDeletes.get())

            // Once connectivity returns, deleteToken succeeds, marks the damaged record covered for FCM,
            // restores Push token acquisition, and retains the damaged file on disk for private-data cleanup.
            platform.failFcmTokenDeletes = false
            assertEquals("fresh-after-recovery-token", delivery.fetchFcmTokenForOwner(owner))
            assertFalse(store.pendingFcmTokenDelete())
            assertEquals(1, store.coveredUnreadableFcmWipeRecords().size)
            assertTrue(corruptFile.isFile)
            assertEquals(1, tokenReads.get())
            assertEquals(listOf("deleteToken:false", "deleteToken:true", "readToken"), platform.fcmLifecycleEvents)

            // Later reads with the same retained damaged record succeed without re-deleting the fresh token.
            assertEquals("fresh-after-recovery-token", delivery.fetchFcmTokenForOwner(owner))
            assertEquals(2, platform.fcmTokenDeletes.get())
            assertEquals(2, tokenReads.get())
        }

    /** A retry after delete timeout awaits the same in-flight Firebase deletion instead of starting a second one. */
    @Test
    fun singleFlightFcmTokenDeleteTimeoutRetryAwaitsSameInFlightTask() =
        runBlocking {
            val starts = AtomicInteger()
            val firstCallback = CompletableDeferred<(Boolean) -> Unit>()
            val deleter =
                SingleFlightFcmTokenDeleter(timeoutMs = 50L) { onComplete ->
                    if (starts.incrementAndGet() == 1) {
                        firstCallback.complete(onComplete)
                    } else {
                        onComplete(true)
                    }
                }
            assertFalse("first call must time out while Firebase task is still running", deleter.delete())
            assertEquals(1, starts.get())
            val retry = async { deleter.delete() }
            delay(15L)
            assertEquals("retry must await the existing in-flight task", 1, starts.get())
            firstCallback.await().invoke(true)
            assertTrue("retry must succeed once the single in-flight deletion completes", retry.await())
            assertEquals(1, starts.get())
            assertTrue("a later delete after completion may start a fresh task", deleter.delete())
            assertEquals(2, starts.get())
        }

    private companion object {
        const val WIPE_TIMEOUT_MILLIS = 10_000L
    }
}
