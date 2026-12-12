package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalCleanupReportFfi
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** #4081: removing the last signed-in account turns auto-init off; an in-flight selection cannot undo it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
internal class FcmAutoInitSignOutTest : ExternalSignerSignOutFixture() {
    @Test
    fun signingOutTheLastAccountTurnsAutoInitOff() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertTrue("the signed-out entry must remain listed", engineSignedOut)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertTrue("sign-out must never enable auto-init", true !in platform.autoInitWrites)
        }

    @Test
    fun selectionResumedAfterLastSignerWipeLeavesAutoInitOffWithoutToken() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = AtomicInteger()
            val store = PushTokenStore.create(context)
            val state = fcmState(store, platform) { tokenReads.incrementAndGet().let { "late-token" } }
            val selectionOwner = state.captureOwner("the signed-in signer must own delivery before the wipe")
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            platform.autoInitWrites.clear()
            tokenReads.set(0)
            // Positive control: push storage is ready, so only the ownership fence can stop the token read.
            assertTrue(store.registrationAllowed())
            assertFalse(state.notificationDelivery.selectFcmDelivery(selectionOwner))
            val writes = platform.autoInitWrites.toList()
            assertTrue("a wiped owner must not turn auto-init on: $writes", true !in writes)
            assertEquals(0, tokenReads.get())
            assertNull(store.lastToken())
        }

    @Test
    fun wipeDuringSelectionTokenReadLeavesAutoInitOffWithoutToken() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context)
            lateinit var state: WhiteNoiseAppState
            val wiped = AtomicBoolean(false)
            state =
                fcmState(store, platform) {
                    val completion = withTimeout(WIPE_TIMEOUT_MILLIS) { state.signOutAndWipeActiveAccount() }
                    wiped.set(checkNotNull(completion).native.localCleanup.completed)
                    "token-read-across-wipe"
                }
            val selectionOwner = state.captureOwner()
            assertTrue(store.registrationAllowed())
            assertFalse(state.notificationDelivery.selectFcmDelivery(selectionOwner))
            assertTrue("the wipe must complete during the token read", wiped.get())
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertNull(store.lastToken())
        }

    @Test
    fun incompleteSignOutAfterNativeDisableTurnsAutoInitOff() =
        runBlocking {
            signOutOutcome = signOutOutcome.copy(localCleanup = LocalCleanupReportFfi(false, "report cleanup"))
            listAccountsFailure = IOException("readback unavailable")
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())
            assertEquals(accountRef, state.activeAccountRef)
            assertFalse(nativePushEnabled)
            assertEquals(false, platform.autoInitWrites.lastOrNull())
            assertTrue(true !in platform.autoInitWrites)
        }

    @Test
    fun signOutWithAnotherPushAccountKeepsAutoInit() =
        runBlocking {
            addOtherAccount(nativePush = true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            assertEquals(otherAccountRef, state.activeAccountRef)
            val writes = platform.autoInitWrites.toList()
            assertFalse("a remaining Push account must keep auto-init: $writes", false in writes)
        }

    @Test
    fun wipeCancelledAfterItsNativeCommitTurnsAutoInitOff() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context).apply { setToken("cancelled-wipe-token") }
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

    @Test
    fun wipingTheOnlyPushAccountBesideALocalSignerTurnsAutoInitOff() =
        runBlocking {
            addOtherAccount(nativePush = false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertTrue("a signer must survive the wipe", state.accounts.any { it.label == otherAccountRef })
            assertEquals(false, platform.autoInitWrites.lastOrNull())
        }

    @Test
    fun wipeWithAnotherPushAccountKeepsAutoInit() =
        runBlocking {
            addOtherAccount(nativePush = true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = appState(profileReader = { null }, nativePushFallbackPlatform = platform)
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            val writes = platform.autoInitWrites.toList()
            assertFalse("a remaining Push account must keep auto-init: $writes", false in writes)
        }

    @Test
    fun wipeWithUnreadableAccountsAfterwardsRecordsPendingSync() =
        runBlocking {
            addOtherAccount()
            val store = PushTokenStore.create(context)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state =
                appState(pushTokenStore = store, profileReader = { null }, nativePushFallbackPlatform = platform)
            store.clearPendingNativePushRegistrationSync()
            beforeWipeReply = { listAccountsFailure = IOException("account list unavailable") }
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)
            assertTrue("the next sync must settle auto-init", store.nativePushRegistrationSyncPending())
            assertTrue("an unread demand never turns auto-init on", true !in platform.autoInitWrites)
        }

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

    @Test
    fun onlineLastAccountWipeDeletesFcmTokenAfterDisablingAutoInit() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val store = PushTokenStore.create(context).apply { setToken("old-account-token") }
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

    @Test
    fun offlineLastAccountWipeCompletesPendingDeleteBeforeNewAccountReadsToken() =
        runBlocking {
            val offlinePlatform = RecordingNativePushFallbackPlatform(context).apply { failFcmTokenDeletes = true }
            val store = PushTokenStore.create(context).apply { setToken("wiped-account-token") }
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
            val reader = recordingReader(restartedPlatform, tokenReads, "fresh-account-token")
            val newAccountState = fcmState(restartedStore, restartedPlatform, reader)
            val owner = newAccountState.captureOwner()
            val blocked = newAccountState.notificationDelivery.fetchFcmTokenForOwner(owner)
            assertNull("offline pending deletion must block token reads", blocked)
            assertEquals(0, tokenReads.get())
            assertTrue(restartedStore.pendingFcmTokenDelete())

            restartedPlatform.failFcmTokenDeletes = false
            restartedPlatform.fcmLifecycleEvents.clear()
            assertEquals("fresh-account-token", newAccountState.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertEquals(1, tokenReads.get())
            assertFalse(restartedStore.pendingFcmTokenDelete())
            assertEquals("fresh-account-token", restartedStore.lastToken())
            assertEquals(listOf("deleteToken:true", "readToken"), restartedPlatform.fcmLifecycleEvents)
        }

    @Test
    fun processStopAfterNativeCommitReconcilesWipeJournalBeforeTokenRead() =
        runBlocking {
            val store = PushTokenStore.create(context).apply { setToken("old-wiped-token") }
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = AtomicInteger()
            val state = fcmState(store, platform, recordingReader(platform, tokenReads, "fresh-after-crash-token"))
            val entry = AccountWipeCleanup("wiped-account", null, fcmTokenDelete = true)
            assertTrue(state.accountWipeCleanupJournal().record(entry))
            assertFalse(store.pendingFcmTokenDelete())
            val owner = state.captureOwner()

            listAccountsFailure = IOException("account list unavailable")
            assertNull(state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertEquals(0, tokenReads.get())

            listAccountsFailure = null
            assertEquals("fresh-after-crash-token", state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertEquals(1, tokenReads.get())
            assertFalse(store.pendingFcmTokenDelete())
            assertEquals(false, state.readAccountWipeCleanup { pendingFor("wiped-account") }?.fcmTokenDelete)
            assertEquals(listOf("deleteToken:true", "readToken"), platform.fcmLifecycleEvents)
        }

    @Test
    fun processStopBeforeNativeCommitDisarmsJournalWithoutDeletingLiveToken() =
        runBlocking {
            val store = PushTokenStore.create(context)
            val platform = RecordingNativePushFallbackPlatform(context)
            val state = fcmState(store, platform) { "live-account-token" }
            val entry = AccountWipeCleanup(accountRef, null, fcmTokenDelete = true)
            assertTrue(state.accountWipeCleanupJournal().record(entry))
            val owner = state.captureOwner()
            assertEquals("live-account-token", state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertEquals(0, platform.fcmTokenDeletes.get())
            assertEquals(false, state.readAccountWipeCleanup { pendingFor(accountRef) }?.fcmTokenDelete)
        }

    @Test
    fun unreadableWipeJournalBlocksWhenDeleteFailsAndRestoresPushAfterDeleteSucceeds() =
        runBlocking {
            val store = PushTokenStore.create(context).apply { setToken("old-wiped-token") }
            val platform = RecordingNativePushFallbackPlatform(context).apply { failFcmTokenDeletes = true }
            val tokenReads = AtomicInteger()
            val state = fcmState(store, platform, recordingReader(platform, tokenReads, "fresh-after-recovery-token"))
            val journalDir = context.noBackupFilesDir.resolve("account-wipe-cleanup")
            assertTrue(journalDir.isDirectory || journalDir.mkdirs())
            val corruptFile = journalDir.resolve("corrupt-wiped-account.json").apply { writeText("{not-valid-json") }
            val owner = state.captureOwner()

            assertNull(state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertTrue(store.pendingFcmTokenDelete())
            assertTrue(store.coveredUnreadableFcmWipeRecords().isEmpty())
            assertTrue(corruptFile.isFile)
            assertEquals(0, tokenReads.get())
            assertEquals(1, platform.fcmTokenDeletes.get())

            platform.failFcmTokenDeletes = false
            assertEquals("fresh-after-recovery-token", state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertFalse(store.pendingFcmTokenDelete())
            assertEquals(1, store.coveredUnreadableFcmWipeRecords().size)
            assertTrue(corruptFile.isFile)
            assertEquals(1, tokenReads.get())
            assertEquals(listOf("deleteToken:false", "deleteToken:true", "readToken"), platform.fcmLifecycleEvents)

            assertEquals("fresh-after-recovery-token", state.notificationDelivery.fetchFcmTokenForOwner(owner))
            assertEquals(2, platform.fcmTokenDeletes.get())
            assertEquals(2, tokenReads.get())
        }

    @Test
    fun singleFlightFcmTokenDeleteTimeoutRetryAwaitsSameInFlightTask() =
        runBlocking {
            val starts = AtomicInteger()
            val firstCallback = CompletableDeferred<(Boolean) -> Unit>()
            val deleter =
                SingleFlightFcmTokenDeleter(timeoutMs = 50L) { onComplete ->
                    if (starts.incrementAndGet() == 1) firstCallback.complete(onComplete) else onComplete(true)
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

    private fun addOtherAccount(nativePush: Boolean? = null) {
        additionalAccounts =
            listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
        if (nativePush != null) additionalNativePush[otherAccountRef] = nativePush
    }

    private fun fcmState(
        store: PushTokenStore,
        platform: RecordingNativePushFallbackPlatform,
        fcmTokenReader: suspend () -> String?,
    ) = appState(
        pushTokenStore = store,
        nativePushFallbackPlatform = platform,
        pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
        fcmTokenReader = fcmTokenReader,
        nativePushCapabilityResolver = { NativePushCapability.Available },
    )

    private fun recordingReader(
        platform: RecordingNativePushFallbackPlatform,
        reads: AtomicInteger,
        token: String,
    ): suspend () -> String? =
        {
            platform.fcmLifecycleEvents += "readToken"
            reads.incrementAndGet()
            token
        }

    private fun WhiteNoiseAppState.captureOwner(message: String? = null) =
        notificationDelivery.captureNotificationDeliveryModeOwner(
            notificationDelivery.notificationDeliveryModeIntent.capture(),
        ) ?: error(message ?: "delivery mode owner missing")

    private companion object {
        const val WIPE_TIMEOUT_MILLIS = 10_000L
    }
}
