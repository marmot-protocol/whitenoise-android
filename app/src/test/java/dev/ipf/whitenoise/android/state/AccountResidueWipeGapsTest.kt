package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.audio.VoiceRecorder
import dev.ipf.whitenoise.android.audio.sweepOrphanedVoiceDraftPlaybacks
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * Verifies Sign Out & Wipe and post-crash reconciliation durably remove legacy drafts and all six
 * account-scoped preference stores without disturbing surviving accounts (#5132).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountResidueWipeGapsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val keyProvider =
        object : SecureStoreKeyProvider {
            override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 11 }, "AES")
        }

    @Before
    fun setUp() {
        LegacyDraftMigrationSource.installKeyProvider(keyProvider)
        VoiceDraftCipher.installKeyProvider(keyProvider)
        resetSharedSignInAlertsForTest()
        clearBackingPrefs()
    }

    @After
    fun tearDown() {
        LegacyDraftMigrationSource.installKeyProvider(null)
        VoiceDraftCipher.installKeyProvider(null)
        resetSharedSignInAlertsForTest()
        clearBackingPrefs()
    }

    @Test
    fun wipeAndCrashReconciliationDurablyClearLegacyDraftsAndSixPreferenceStores() =
        runBlocking {
            val state = appState()
            seedAll(state, LEAVING)
            seedAll(state, STAYING)

            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = accountId(LEAVING),
                knownGroupIds = setOf(GROUP),
            )
            assertResidue(state, LEAVING, present = false)
            assertResidue(state, STAYING, present = true)

            // Re-seed LEAVING as if a crash killed the process after native wipe committed.
            seedAll(state, LEAVING)
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), token)
            withTimeout(5_000L) {
                while (legacyDraftKey(LEAVING) in state.legacyDraftMigrationSource.read()) delay(10)
                while (signInAlertPrefs().all.keys.any { it.startsWith("${accountId(LEAVING)}.") }) delay(10)
                while (LEAVING in missedLinksPrefs().all) delay(10)
                while (LEAVING in requestHistoryPrefs().all) delay(10)
                while (linkedNoticePrefs().all.keys.any { it.endsWith(":$LEAVING:slot1") }) delay(10)
                while (state.chatMutePreferences.mode(LEAVING, GROUP) != ChatNotifyMode.ALL) delay(10)
                while (state.defaultDisappearingMessagesPreferences.durationFor(LEAVING) != 0L) delay(10)
            }
            assertResidue(state, LEAVING, present = false)
            assertResidue(state, STAYING, present = true)
        }

    @Test
    fun wipedLegacyDraftCannotResurrectAndLastWipeClearsKeystoreFile() =
        runBlocking {
            val state = appState()
            seedLegacyDraft(LEAVING, "departing secret draft")
            seedLegacyDraft(STAYING, "surviving draft")

            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = accountId(LEAVING),
                knownGroupIds = setOf(GROUP),
            )
            val afterFirstWipe = state.legacyDraftMigrationSource.read()
            assertFalse(legacyDraftKey(LEAVING) in afterFirstWipe)
            assertEquals("surviving draft", afterFirstWipe[legacyDraftKey(STAYING)])

            state.clearWipedAccountResidue(
                STAYING,
                wipedShareAccount = accountId(STAYING),
                knownGroupIds = setOf(GROUP),
            )
            assertTrue(state.legacyDraftMigrationSource.read().isEmpty())
            assertTrue(legacyDraftPrefs().all.isEmpty())
        }

    @Test
    fun failedDeviceLinkHistoryCommitDoesNotAbortWipeCleanupOrAccountSwitch() =
        runMainLooperTest {
            var failHistoryCommit = false
            val durableHistory = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf(LEAVING, STAYING)) }
            val faultyContext =
                failingCommitPrefsContext("device_link_request_history", durableHistory) { failHistoryCommit }
            val state = appStateWithWipeRuntime(faultyContext)
            val seenAtMs = System.currentTimeMillis()
            requestHistoryPrefs()
                .edit()
                .putStringSet(LEAVING, setOf("$seenAtMs:prompt-$LEAVING"))
                .putStringSet(STAYING, setOf("$seenAtMs:prompt-$STAYING"))
                .commit()
            // Instantiate the watcher on the faulty context before wiping so forgetAccount hits the injected fault.
            state.deviceLinkRequests.reoffer()
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
            val qrCard = File(sharedDir, "${sharedPlaintextPrefix(context, LEAVING)}qr-card.png")
            qrCard.writeBytes(byteArrayOf(1, 2, 3))

            failHistoryCommit = true
            val completion = state.signOutAndWipeActiveAccount()
            assertNotNull("failed device-link history commit must not abort wipe", completion)
            assertEquals("surviving account must become active", STAYING, state.activeAccountRef)
            assertFalse("media and QR cleanup must still run", qrCard.exists())
            assertFalse("failed commit already evicted key from memory", LEAVING in requestHistoryPrefs().all)
            assertTrue("failed commit left leaving key on durable disk", LEAVING in durableHistory)
            assertTrue("surviving key remains on durable disk", STAYING in durableHistory)

            failHistoryCommit = false
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING)), token)
            withTimeout(5_000L) {
                while (LEAVING in durableHistory) delay(10)
            }
            assertFalse("retry must remove retained pending account from durable disk", LEAVING in durableHistory)
            assertTrue("retry must preserve surviving account on durable disk", STAYING in durableHistory)
        }

    /** Completing a wipe leaves a pending survivor available in onboarding without activating it. */
    @Test
    fun wipeKeepsAnUnfinishedSurvivorInTheProfileChooser() =
        runMainLooperTest {
            val state = appStateWithWipeRuntime(context, survivorSetup = setupSnapshot())
            assertTrue(checkNotNull(state.signOutAndWipeActiveAccount()).native.localCleanup.completed)

            assertNull(state.activeAccountRef)
            assertEquals(AppPhase.Onboarding, state.phase)
            assertEquals(listOf(STAYING), state.accounts.map { it.label })
            assertFalse(state.accountSetup.eligible(state.accounts.single()))
        }

    @Test
    fun unchangedReconciliationKeepsInFlightRereadForSurvivingAccount() =
        runBlocking {
            val rereadStarted = CompletableDeferred<Unit>()
            val releaseReread = CompletableDeferred<Unit>()
            val keptWatcher =
                DeviceLinkRequestWatcher(
                    readSnapshot = { account ->
                        rereadStarted.complete(Unit)
                        releaseReread.await()
                        linkSnapshot("p-$account")
                    },
                )
            val rereadJob = launch { keptWatcher.reread(STAYING) }
            rereadStarted.await()
            keptWatcher.removeAccounts(AccountResidueMatch.absentFrom(listOf(account(STAYING))))
            releaseReread.complete(Unit)
            rereadJob.join()
            assertNotNull(
                "unchanged inventory must not drop surviving reread",
                keptWatcher.prompt(STAYING, "p-$STAYING"),
            )
            assertEquals(1L, keptWatcher.successfulReads[STAYING])
        }

    @Test
    fun reconciliationRetiresOnlyRemovedAccountsDuringInFlightLinkReads() =
        runBlocking {
            val leavingStarted = CompletableDeferred<Unit>()
            val releaseLeaving = CompletableDeferred<Unit>()
            val leavingWatcher =
                DeviceLinkRequestWatcher(
                    readSnapshot = { account ->
                        leavingStarted.complete(Unit)
                        releaseLeaving.await()
                        linkSnapshot("p-$account")
                    },
                )
            val leavingJob = launch { leavingWatcher.reread(LEAVING) }
            leavingStarted.await()
            leavingWatcher.removeAccounts(AccountResidueMatch.absentFrom(listOf(account(STAYING))))
            releaseLeaving.complete(Unit)
            leavingJob.join()
            assertNull("removed account must stay retired after reread", leavingWatcher.prompt(LEAVING, "p-$LEAVING"))
            assertFalse(LEAVING in leavingWatcher.successfulReads)

            val refreshStarted = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()
            val mixedWatcher =
                DeviceLinkRequestWatcher(
                    readSnapshot = { account ->
                        if (account == LEAVING) {
                            refreshStarted.complete(Unit)
                            releaseRefresh.await()
                        }
                        linkSnapshot("p-$account")
                    },
                )
            val refreshJob = launch { mixedWatcher.refresh(listOf(LEAVING, STAYING)) }
            refreshStarted.await()
            mixedWatcher.removeAccounts(AccountResidueMatch.absentFrom(listOf(account(STAYING))))
            releaseRefresh.complete(Unit)
            refreshJob.join()
            assertNull("removed account must stay retired after refresh", mixedWatcher.prompt(LEAVING, "p-$LEAVING"))
            assertNotNull("surviving account must publish from refresh", mixedWatcher.prompt(STAYING, "p-$STAYING"))
            assertFalse(LEAVING in mixedWatcher.successfulReads)
            assertEquals(1L, mixedWatcher.successfulReads[STAYING])
        }

    @Test
    fun startupVoiceDraftSweepDeletesOrphanWhilePreservingLiveHandle() {
        val cacheRoot = File(context.cacheDir, "voice-sweep-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val voiceDir = File(cacheRoot, MediaCacheDirs.VOICE).apply { mkdirs() }
            val audioBytes = byteArrayOf(11, 22, 33, 44)
            val source = File(cacheRoot, "source.${VoiceRecorder.FILE_EXTENSION}").apply { writeBytes(audioBytes) }
            val encrypted = File(cacheRoot, "take.${VoiceDraftCipher.ENCRYPTED_EXTENSION}")
            assertTrue(VoiceDraftCipher.encryptToFile(source, encrypted))

            val liveHandle = checkNotNull(VoiceDraftCipher.materializeEphemeral(encrypted, voiceDir))
            val orphanName = "${VoiceDraftCipher.EPHEMERAL_PLAYBACK_PREFIX}orphan.${VoiceRecorder.FILE_EXTENSION}"
            val orphan = File(voiceDir, orphanName).apply { writeBytes(byteArrayOf(9, 8, 7)) }

            sweepOrphanedVoiceDraftPlaybacks(cacheRoot)

            assertFalse("unheld orphan playback file must be deleted", orphan.exists())
            assertTrue("live materialized playback handle must survive sweep", liveHandle.file.isFile)
            assertTrue(liveHandle.file.readBytes().contentEquals(audioBytes))

            liveHandle.close()
            assertFalse("closing handle must delete the ephemeral plaintext file", liveHandle.file.exists())
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun missedDeviceLinkDeletionRemainsRetryableWhenConcurrentRereadPublishesBeforeCommit() =
        runBlocking {
            val nowSec = System.currentTimeMillis() / 1_000L
            missedLinksPrefs()
                .edit()
                .putStringSet(LEAVING, setOf("$nowSec:false:missed-$LEAVING"))
                .putStringSet(STAYING, setOf("$nowSec:false:missed-$STAYING"))
                .commit()
            var failCommit = true
            val durableMissed = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf(LEAVING, STAYING)) }
            val faultyContext = failingCommitPrefsContext("missed_device_links", durableMissed) { failCommit }
            val rereadStarted = CompletableDeferred<Unit>()
            val releaseReread = CompletableDeferred<Unit>()
            var gateStayingReread = false
            val watcher =
                DeviceLinkRequestWatcher(
                    readSnapshot = { account ->
                        if (gateStayingReread && account == STAYING) {
                            rereadStarted.complete(Unit)
                            releaseReread.await()
                        }
                        linkSnapshot("p-$account")
                    },
                    records = DeviceLinkRequestRecords(faultyContext),
                )
            watcher.refresh(listOf(LEAVING, STAYING))
            gateStayingReread = true
            val rereadJob = launch(Dispatchers.Default) { watcher.reread(STAYING) }
            rereadStarted.await()

            var interleaved = false
            watcher.beforeDurableRemovalForTests = {
                if (!interleaved) {
                    interleaved = true
                    releaseReread.complete(Unit)
                    runBlocking { withTimeout(5_000L) { rereadJob.join() } }
                }
            }
            val match = AccountResidueMatch.absentFrom(listOf(account(STAYING)))
            assertTrue(runCatching { watcher.removeAccounts(match) }.isFailure)
            assertFalse("async observe apply evicted leaving key from memory", LEAVING in missedLinksPrefs().all)
            assertTrue("failed commit left leaving missed-link history on durable disk", LEAVING in durableMissed)
            assertEquals(listOf("missed-$STAYING"), watcher.attempts!!.missed(STAYING).map { it.id })

            failCommit = false
            watcher.removeAccounts(match)
            assertFalse("retry commit must remove leaving missed-link history from disk", LEAVING in durableMissed)
            assertTrue("surviving missed-link history must stay on durable disk", STAYING in durableMissed)
            assertEquals(listOf("missed-$STAYING"), watcher.attempts!!.missed(STAYING).map { it.id })
        }

    private fun seedAll(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        seedLegacyDraft(account, "legacy draft for $account")
        state.defaultDisappearingMessagesPreferences.setDuration(account, 3_600L)
        state.chatMutePreferences.setNotifyForMode(account, GROUP, ChatNotifyMode.MENTIONS_ONLY)
        LinkedDeviceNotices.shared(context).dismissPostLinkNotice(account, "slot1")
        linkedNoticePrefs().edit().putLong(legacyReadyKey(account), 1L).commit()
        val seenAtMs = System.currentTimeMillis()
        missedLinksPrefs().edit().putStringSet(account, setOf("$seenAtMs:false:prompt-$account")).commit()
        requestHistoryPrefs().edit().putStringSet(account, setOf("$seenAtMs:prompt-$account")).commit()
        PreferencesSignInAlertStore(signInAlertPrefs()).write(
            accountId(account),
            SignInAlertRecord(mine = setOf("slot-$account"), announcedSignIns = setOf("slot-$account")),
        )
    }

    private fun assertResidue(
        state: WhiteNoiseAppState,
        account: String,
        present: Boolean,
    ) {
        val draftPresent = legacyDraftKey(account) in state.legacyDraftMigrationSource.read()
        assertEquals("legacy draft for $account", present, draftPresent)
        val disappearingKey = checkNotNull(DefaultDisappearingMessagesPreferences.preferenceKey(account))
        assertEquals("disappearing pref on disk for $account", present, disappearingKey in state.preferences.all)
        assertEquals(
            "disappearing state in memory for $account",
            if (present) 3_600L else 0L,
            state.defaultDisappearingMessagesPreferences.durationFor(account),
        )
        assertEquals(
            "chat mute in memory for $account",
            if (present) ChatNotifyMode.MENTIONS_ONLY else ChatNotifyMode.ALL,
            state.chatMutePreferences.mode(account, GROUP),
        )
        assertEquals(
            "chat mute on disk for $account",
            if (present) ChatNotifyMode.MENTIONS_ONLY else ChatNotifyMode.ALL,
            ChatMutePreferences(context).mode(account, GROUP),
        )
        assertEquals(
            "linked device notice for $account",
            present,
            LinkedDeviceNotices.shared(context).postLinkNoticeDismissed(account, "slot1"),
        )
        assertEquals("old ready banner for $account", present, legacyReadyKey(account) in linkedNoticePrefs().all)
        assertEquals("missed device links for $account", present, account in missedLinksPrefs().all)
        assertEquals("device link request history for $account", present, account in requestHistoryPrefs().all)
        val alertPrefix = "${accountId(account)}."
        val hasAlerts = signInAlertPrefs().all.keys.any { it.startsWith(alertPrefix) }
        assertEquals("sign-in alerts for $account", present, hasAlerts)
    }

    private fun seedLegacyDraft(
        account: String,
        text: String,
    ) {
        val store = KeystoreSecureStore(context, LegacyDraftMigrationSource.SECURE_FILE, keyProvider)
        assertTrue(store.putAllDurably(mapOf(legacyDraftKey(account) to text)))
    }

    private fun clearBackingPrefs() {
        listOf(
            LegacyDraftMigrationSource.SECURE_FILE,
            "whitenoise",
            "whitenoise.chat_mute",
            LinkedDeviceNotices.PREFERENCES_NAME,
            "missed_device_links",
            "device_link_request_history",
            PreferencesSignInAlertStore.PREFERENCES_NAME,
        ).forEach { name ->
            prefs(name)
                .edit()
                .clear()
                .commit()
        }
    }

    /** Written by versions that had a "Ready for linked devices" banner. */
    private fun legacyReadyKey(account: String) = "ready_until.${account.lowercase()}:$GROUP"

    private fun legacyDraftKey(account: String) = "${accountId(account)} $GROUP"

    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private fun legacyDraftPrefs() = prefs(LegacyDraftMigrationSource.SECURE_FILE)

    private fun linkedNoticePrefs() = prefs(LinkedDeviceNotices.PREFERENCES_NAME)

    private fun missedLinksPrefs() = prefs("missed_device_links")

    private fun requestHistoryPrefs() = prefs("device_link_request_history")

    private fun signInAlertPrefs() = prefs(PreferencesSignInAlertStore.PREFERENCES_NAME)

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = LEAVING,
        )

    /** Models a successful native wipe with a healthy or unfinished survivor. */
    @Suppress("UNCHECKED_CAST")
    private fun appStateWithWipeRuntime(
        appContext: Context,
        survivorSetup: OnboardingSnapshotFfi? = null,
    ): WhiteNoiseAppState {
        var wiped = false
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "signOutAndWipe" -> {
                        wiped = true
                        WipeOutcomeFfi(
                            groupsLeft = 0u,
                            groupLeaveFailures = emptyList(),
                            keyPackagesDeleted = 1u,
                            keyPackageFailures = emptyList(),
                            localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                            groupsLeftToSiblings = 0u,
                            siblingsNotReached = false,
                        )
                    }
                    "listAccounts" ->
                        if (wiped) listOf(account(STAYING)) else listOf(account(LEAVING), account(STAYING))
                    "signInAccount" -> Unit
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> survivorSetup
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    "toString" -> "AccountResidueWipeGapsMarmotFake"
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
        return WhiteNoiseAppState(
            context = appContext,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = LEAVING,
            initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
        )
    }

    private fun failingCommitPrefsContext(
        targetName: String,
        durableKeys: MutableSet<String>,
        shouldFail: () -> Boolean,
    ): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != targetName) return delegate
                return Proxy.newProxyInstance(
                    SharedPreferences::class.java.classLoader,
                    arrayOf(SharedPreferences::class.java),
                ) { _, method, args ->
                    if (method.name == "edit") {
                        val editor = delegate.edit()
                        val removed = mutableSetOf<String>()
                        val added = mutableSetOf<String>()
                        var cleared = false
                        Proxy.newProxyInstance(
                            SharedPreferences.Editor::class.java.classLoader,
                            arrayOf(SharedPreferences.Editor::class.java),
                        ) { proxy, editorMethod, editorArgs ->
                            when (editorMethod.name) {
                                "remove" -> (editorArgs?.firstOrNull() as? String)?.let(removed::add)
                                "putStringSet" -> (editorArgs?.firstOrNull() as? String)?.let(added::add)
                                "clear" -> cleared = true
                            }
                            if (editorMethod.name == "commit") {
                                // Mirror Android SharedPreferencesImpl: memory updates before disk write fails.
                                val ok = editor.commit()
                                if (shouldFail()) {
                                    false
                                } else {
                                    if (ok) {
                                        if (cleared) durableKeys.clear()
                                        durableKeys.removeAll(removed)
                                        durableKeys.addAll(added)
                                    }
                                    ok
                                }
                            } else {
                                val result = editorMethod.invoke(editor, *(editorArgs ?: emptyArray()))
                                if (result === editor) proxy else result
                            }
                        }
                    } else {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    }
                } as SharedPreferences
            }
        }

    private fun linkSnapshot(promptId: String) =
        DeviceLinkSnapshotFfi(
            newDevice = null,
            prompts =
                listOf(
                    DeviceLinkPromptFfi(
                        promptId = promptId,
                        slotIdHex = null,
                        requestedAt = 10uL,
                        state = DeviceLinkPromptStateFfi.Preparing,
                    ),
                ),
            moves = emptyList(),
            deviceGroupStalled = false,
        )

    private fun account(label: String) =
        StateRecords.accountSummary(
            label = label,
            accountIdHex = accountId(label),
            signedOut = false,
            running = true,
        )

    private fun accountId(label: String) =
        label
            .hashCode()
            .toUInt()
            .toString(16)
            .padStart(8, '0')

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
    }
}
