package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.audio.VoiceRecorder
import dev.ipf.whitenoise.android.audio.sweepOrphanedVoiceDraftPlaybacks
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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

/**
 * Verifies Sign Out & Wipe and post-crash reconciliation durably remove legacy drafts and all six
 * account-scoped preference stores without disturbing surviving accounts (#5132).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountResidueWipeGapsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val keyProvider = fixedKeyProvider(testAesKey(11))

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
            val state = context.residueAppState(LEAVING, STAYING)
            seedAll(state, LEAVING)
            seedAll(state, STAYING)
            state.wipeAccount(LEAVING)
            assertResidue(state, LEAVING, present = false)
            assertResidue(state, STAYING, present = true)

            seedAll(state, LEAVING)
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(residueAccount(STAYING)), token)
            withTimeout(5_000L) {
                while (legacyDraftKey(LEAVING) in state.legacyDraftMigrationSource.read()) delay(10)
                while (signInAlertPrefs().all.keys.any { it.startsWith("${residueAccountId(LEAVING)}.") }) delay(10)
                while (LEAVING in missedLinksPrefs().all || LEAVING in requestHistoryPrefs().all) delay(10)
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
            val state = context.residueAppState(LEAVING, STAYING)
            seedLegacyDraft(LEAVING, "departing secret draft")
            seedLegacyDraft(STAYING, "surviving draft")

            state.wipeAccount(LEAVING)
            val afterFirstWipe = state.legacyDraftMigrationSource.read()
            assertFalse(legacyDraftKey(LEAVING) in afterFirstWipe)
            assertEquals("surviving draft", afterFirstWipe[legacyDraftKey(STAYING)])

            state.wipeAccount(STAYING)
            assertTrue(state.legacyDraftMigrationSource.read().isEmpty())
            assertTrue(context.privatePrefs(LegacyDraftMigrationSource.SECURE_FILE).all.isEmpty())
        }

    @Test
    fun failedDeviceLinkHistoryCommitDoesNotAbortWipeCleanupOrAccountSwitch() =
        runBlocking {
            var failHistoryCommit = false
            val durableHistory = durableSet(LEAVING, STAYING)
            val faulty = failingCommitPrefsContext("device_link_request_history", durableHistory) { failHistoryCommit }
            val state = appStateWithWipeRuntime(faulty)
            val seenAtMs = System.currentTimeMillis()
            requestHistoryPrefs()
                .edit()
                .putStringSet(LEAVING, setOf("$seenAtMs:prompt-$LEAVING"))
                .putStringSet(STAYING, setOf("$seenAtMs:prompt-$STAYING"))
                .commit()
            state.deviceLinkRequests.reoffer()
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
            val qrCard = File(sharedDir, "${sharedPlaintextPrefix(context, LEAVING)}qr-card.png")
            qrCard.writeBytes(byteArrayOf(1, 2, 3))

            failHistoryCommit = true
            assertNotNull("failed device-link history commit must not abort wipe", state.signOutAndWipeActiveAccount())
            assertEquals("surviving account must become active", STAYING, state.activeAccountRef)
            assertFalse("media and QR cleanup must still run", qrCard.exists())
            assertFalse("failed commit already evicted key from memory", LEAVING in requestHistoryPrefs().all)
            assertTrue("failed commit left leaving key on durable disk", LEAVING in durableHistory)
            assertTrue("surviving key remains on durable disk", STAYING in durableHistory)

            failHistoryCommit = false
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(residueAccount(STAYING)), token)
            withTimeout(5_000L) { while (LEAVING in durableHistory) delay(10) }
            assertFalse("retry must remove retained pending account from durable disk", LEAVING in durableHistory)
            assertTrue("retry must preserve surviving account on durable disk", STAYING in durableHistory)
        }

    @Test
    fun unchangedReconciliationKeepsInFlightRereadForSurvivingAccount() =
        runBlocking {
            val keptWatcher = runInFlightWatcher(holdAccount = STAYING) { reread(STAYING) }
            val prompt = keptWatcher.prompt(STAYING, "p-$STAYING")
            assertNotNull("unchanged inventory must not drop surviving reread", prompt)
            assertEquals(1L, keptWatcher.successfulReads[STAYING])
        }

    @Test
    fun reconciliationRetiresOnlyRemovedAccountsDuringInFlightLinkReads() =
        runBlocking {
            val leavingWatcher = runInFlightWatcher(holdAccount = LEAVING) { reread(LEAVING) }
            assertNull("removed account must stay retired after reread", leavingWatcher.prompt(LEAVING, "p-$LEAVING"))
            assertFalse(LEAVING in leavingWatcher.successfulReads)

            val mixedWatcher = runInFlightWatcher(holdAccount = LEAVING) { refresh(listOf(LEAVING, STAYING)) }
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
            val durableMissed = durableSet(LEAVING, STAYING)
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
            val match = AccountResidueMatch.absentFrom(listOf(residueAccount(STAYING)))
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

    private fun durableSet(vararg keys: String): MutableSet<String> {
        val set = ConcurrentHashMap.newKeySet<String>()
        set.addAll(keys)
        return set
    }

    private suspend fun CoroutineScope.runInFlightWatcher(
        holdAccount: String,
        action: suspend DeviceLinkRequestWatcher.() -> Unit,
    ): DeviceLinkRequestWatcher {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val watcher =
            DeviceLinkRequestWatcher(
                readSnapshot = { account ->
                    if (account == holdAccount) {
                        started.complete(Unit)
                        release.await()
                    }
                    linkSnapshot("p-$account")
                },
            )
        val job = launch { watcher.action() }
        started.await()
        watcher.removeAccounts(AccountResidueMatch.absentFrom(listOf(residueAccount(STAYING))))
        release.complete(Unit)
        job.join()
        return watcher
    }

    private suspend fun WhiteNoiseAppState.wipeAccount(account: String) =
        clearWipedAccountResidue(account, wipedShareAccount = residueAccountId(account), knownGroupIds = setOf(GROUP))

    private fun seedAll(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        seedLegacyDraft(account, "legacy draft for $account")
        state.defaultDisappearingMessagesPreferences.setDuration(account, 3_600L)
        state.chatMutePreferences.setNotifyForMode(account, GROUP, ChatNotifyMode.MENTIONS_ONLY)
        LinkedDeviceNotices.shared(context).dismissPostLinkNotice(account, "slot1")
        LinkedDeviceNotices.shared(context).dismissReadyBanner(account, GROUP)
        val seenAtMs = System.currentTimeMillis()
        missedLinksPrefs().edit().putStringSet(account, setOf("$seenAtMs:false:prompt-$account")).commit()
        requestHistoryPrefs().edit().putStringSet(account, setOf("$seenAtMs:prompt-$account")).commit()
        val record = SignInAlertRecord(mine = setOf("slot-$account"), announcedSignIns = setOf("slot-$account"))
        PreferencesSignInAlertStore(signInAlertPrefs()).write(residueAccountId(account), record)
    }

    private fun assertResidue(
        state: WhiteNoiseAppState,
        account: String,
        present: Boolean,
    ) {
        val hasDraft = legacyDraftKey(account) in state.legacyDraftMigrationSource.read()
        assertEquals("legacy draft for $account", present, hasDraft)
        val disappearingKey = checkNotNull(DefaultDisappearingMessagesPreferences.preferenceKey(account))
        assertEquals("disappearing pref on disk for $account", present, disappearingKey in state.preferences.all)
        val expectedDuration = if (present) 3_600L else 0L
        val actualDuration = state.defaultDisappearingMessagesPreferences.durationFor(account)
        assertEquals("disappearing state in memory for $account", expectedDuration, actualDuration)
        val expectedMode = if (present) ChatNotifyMode.MENTIONS_ONLY else ChatNotifyMode.ALL
        assertEquals("chat mute in memory for $account", expectedMode, state.chatMutePreferences.mode(account, GROUP))
        assertEquals("chat mute on disk for $account", expectedMode, ChatMutePreferences(context).mode(account, GROUP))
        val noticeDismissed = LinkedDeviceNotices.shared(context).postLinkNoticeDismissed(account, "slot1")
        assertEquals("linked device notice for $account", present, noticeDismissed)
        assertEquals("missed device links for $account", present, account in missedLinksPrefs().all)
        assertEquals("device link request history for $account", present, account in requestHistoryPrefs().all)
        val hasAlerts = signInAlertPrefs().all.keys.any { it.startsWith("${residueAccountId(account)}.") }
        assertEquals("sign-in alerts for $account", present, hasAlerts)
    }

    private fun seedLegacyDraft(
        account: String,
        text: String,
    ) {
        val store = KeystoreSecureStore(context, LegacyDraftMigrationSource.SECURE_FILE, keyProvider)
        assertTrue(store.putAllDurably(mapOf(legacyDraftKey(account) to text)))
    }

    private fun clearBackingPrefs() =
        context.clearPrefs(
            LegacyDraftMigrationSource.SECURE_FILE,
            "whitenoise",
            "whitenoise.chat_mute",
            LinkedDeviceNotices.PREFERENCES_NAME,
            "missed_device_links",
            "device_link_request_history",
            PreferencesSignInAlertStore.PREFERENCES_NAME,
        )

    private fun legacyDraftKey(account: String) = "${residueAccountId(account)} $GROUP"

    private fun linkedNoticePrefs() = context.privatePrefs(LinkedDeviceNotices.PREFERENCES_NAME)

    private fun missedLinksPrefs() = context.privatePrefs("missed_device_links")

    private fun requestHistoryPrefs() = context.privatePrefs("device_link_request_history")

    private fun signInAlertPrefs() = context.privatePrefs(PreferencesSignInAlertStore.PREFERENCES_NAME)

    private fun appStateWithWipeRuntime(appContext: Context): WhiteNoiseAppState {
        var wiped = false
        val marmot =
            marmotInterfaceProxy("AccountResidueWipeGapsMarmotFake") { name, arguments ->
                when (name) {
                    "signOutAndWipe" -> {
                        wiped = true
                        val local = LocalCleanupReportFfi(completed = true, reason = null)
                        WipeOutcomeFfi(0u, emptyList(), 1u, emptyList(), local, 0u, false)
                    }
                    "listAccounts" -> {
                        val staying = residueAccount(STAYING)
                        if (wiped) listOf(staying) else listOf(residueAccount(LEAVING), staying)
                    }
                    "signInAccount" -> Unit
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    else -> failMarmotSuspend(arguments, UnsupportedOperationException("Unexpected Marmot call: $name"))
                }
            }
        val runtime = AppMarmotRuntime(rootPath = "test", marmot = marmot)
        return appContext.residueAppState(LEAVING, STAYING, initialMarmotRuntime = runtime, draftContext = context)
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
                val loader = SharedPreferences::class.java.classLoader
                return Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                    if (method.name == "edit") {
                        wrapEditor(delegate.edit(), durableKeys, shouldFail)
                    } else {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    }
                } as SharedPreferences
            }
        }

    private fun wrapEditor(
        editor: SharedPreferences.Editor,
        durableKeys: MutableSet<String>,
        shouldFail: () -> Boolean,
    ): Any {
        val removed = mutableSetOf<String>()
        val added = mutableSetOf<String>()
        var cleared = false
        val loader = SharedPreferences.Editor::class.java.classLoader
        return Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "remove" -> (args?.firstOrNull() as? String)?.let(removed::add)
                "putStringSet" -> (args?.firstOrNull() as? String)?.let(added::add)
                "clear" -> cleared = true
            }
            if (method.name == "commit") {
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
                val result = method.invoke(editor, *(args ?: emptyArray()))
                if (result === editor) proxy else result
            }
        }
    }

    private fun linkSnapshot(promptId: String) = testDeviceLinkSnapshot(testDeviceLinkPrompt(promptId, 10uL))

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
    }
}
