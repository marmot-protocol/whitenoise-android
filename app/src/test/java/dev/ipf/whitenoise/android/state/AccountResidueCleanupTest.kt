package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticFileStore
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPreferences
import dev.ipf.whitenoise.android.notifications.EncryptedNotificationReply
import dev.ipf.whitenoise.android.notifications.NotificationActionKind
import dev.ipf.whitenoise.android.notifications.NotificationActionRetryStore
import dev.ipf.whitenoise.android.notifications.NotificationReplyCompletionStore
import dev.ipf.whitenoise.android.notifications.NotificationReplyWorker
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.testNotificationAction
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED_SETTING
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET_SETTING
import dev.ipf.whitenoise.android.ui.common.copySensitiveToClipboard
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import dev.ipf.whitenoise.android.widget.ConversationWidgetChoice
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfiguration
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.nio.file.Files
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Sign Out & Wipe drops the departing account's per-chat choices, queued work and records while a second account on
 * the device keeps its own, including one whose label starts with the departing label (#4620).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountResidueCleanupTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var manager: WorkManager
    private val queued = mutableMapOf<String, List<UUID>>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        manager = WorkManager.getInstance(context)
        ConversationWidgetConfiguration.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
            },
        )
    }

    @After
    fun restoreKeystore() {
        ConversationWidgetConfiguration.installKeyProvider(null)
        AutomaticAttachmentNetworkWaits.installForTest(null)
        Nip55.clearAllSignerPackages(context)
    }

    /**
     * A finished action's WorkManager row can be gone before its account leaves, pruned by WorkManager or by another
     * account's wipe, so the records it left are removed by their owner rather than found through that row.
     */
    @Test
    fun wipeDropsFinishedRecordsWhoseWorkAnotherWipeAlreadyPruned() =
        runBlocking {
            AutomaticAttachmentNetworkWaits.installForTest(
                AutomaticAttachmentNetworkWaits(VolatileAttachmentInstallerHandoffRecordStore()),
            )
            val state = appState()
            seedFinishedRecords(LEAVING)
            seedFinishedRecords(STAYING)
            state.clearWipedAccountResidue(STAYING, wipedShareAccount = null, knownGroupIds = setOf(GROUP))
            assertFinishedRecords(STAYING, present = false)
            assertFinishedRecords(LEAVING, present = true)
            state.clearWipedAccountResidue(LEAVING, wipedShareAccount = null, knownGroupIds = setOf(GROUP))
            assertFinishedRecords(LEAVING, present = false)
        }

    @Test
    fun theSpecReplacingUnfinishedTransfersKeepsTheirTagsButNoTransfer() {
        val work = AttachmentDownloadWorker.buildRequest(transfer(LEAVING), AttachmentDownloadPriority.Automatic)
        manager.enqueue(work).result.get()
        val inert = inertAttachmentWork(checkNotNull(manager.getWorkInfoById(work.id).get()))
        assertEquals(work.id, inert.id)
        assertEquals(work.tags, inert.tags)
        assertEquals(Data.EMPTY, inert.workSpec.input)
        assertNotEquals(true, inert.workSpec.backOffOnSystemInterruptions)
    }

    @Test
    fun wipeDropsOnlyTheDepartingAccountsChoicesWorkAndExports() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            seed(state, STAYING)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            copySensitiveToClipboard(context, "Private key", "nsec1testsecret")
            val exports = File(context.cacheDir, AUDIT_LOG_SHARE_DIRECTORY).apply { mkdirs() }
            File(exports, "staged.zip").writeText("audit copy")
            val originals = outgoingOriginals()
            val shareAccount = accountId(LEAVING)
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))
            state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = true, wipedShareAccount = shareAccount)
            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = shareAccount,
                knownGroupIds = setOf(GROUP),
            )
            assertFalse(clipboard.hasPrimaryClip())
            assertSeeded(state, LEAVING, present = false)
            assertSeeded(state, STAYING, present = true)
            assertQueued(LEAVING, present = false)
            assertQueued(STAYING, present = true)
            assertFalse(routed(LEAVING))
            assertTrue(routed(STAYING))
            assertTrue(translations().getBoolean("global", false))
            assertTrue(MATRIX_DEFAULT in state.preferences.all)
            assertTrue(LEGACY_BUBBLE_GLOBAL in state.preferences.all)
            assertFalse(exports.exists())
            assertEquals(emptyList<File>(), originals.filter(File::exists))
        }

    /**
     * Wiping one account of several clears staged audit exports while preserving device-wide diagnostics and
     * notification emoji artwork for the surviving account; wiping the last account clears every device-wide
     * diagnostic store and notification emoji cache (#5398).
     */
    @Test
    fun lastAccountWipeClearsDiagnosticsAndNotificationEmojiWhileNonLastPreservesDeviceCaches() =
        runBlocking {
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            val dirs = deviceDiagnosticDirs()
            try {
                DictationDiagnostics.setEnabled(true)
                DmCreationDiagnostics.setEnabled(true)
                val emojiFile = seedDeviceDiagnostics(dirs, session = 1)
                assertNotNull(prepareAuditAndDictationLogArchive(context, emptyList(), performanceLogBytes = null))

                // Non-last account wipe clears staged exports while preserving surviving device-wide diagnostics.
                val multiState = appState(accounts = listOf(account(LEAVING), account(STAYING)))
                multiState.clearWipedAccountResidue(
                    LEAVING,
                    wipedShareAccount = accountId(LEAVING),
                    knownGroupIds = setOf(GROUP),
                )
                assertFalse(dirs.auditExports.exists())
                assertTrue(
                    "surviving account keeps dictation diagnostics",
                    dirs.dictation.listFiles()?.isNotEmpty() == true,
                )
                assertTrue(
                    "surviving account keeps DM-create diagnostics",
                    dirs.dmCreate.listFiles()?.isNotEmpty() == true,
                )
                assertTrue(
                    "surviving account keeps performance diagnostics",
                    File(dirs.performance, "performance-session.log").isFile,
                )
                assertTrue("surviving account keeps startup diagnostics", File(dirs.startupFiles, "latest.txt").isFile)
                assertTrue("surviving account keeps notification emoji artwork", emojiFile.isFile)

                // Wiping the final account removes every device-wide diagnostic store and notification emoji cache.
                val lastState = appState(accounts = listOf(account(STAYING)))
                assertNull(
                    lastState.clearWipedAccountResidue(
                        STAYING,
                        wipedShareAccount = accountId(STAYING),
                        knownGroupIds = setOf(GROUP),
                    ),
                )

                assertFalse("dictation diagnostics must be removed on last-account wipe", dirs.dictation.exists())
                assertFalse("DM-create diagnostics must be removed on last-account wipe", dirs.dmCreate.exists())
                assertFalse("performance diagnostics must be removed on last-account wipe", dirs.performance.exists())
                assertFalse("startup files diagnostics must be removed", dirs.startupFiles.exists())
                assertFalse("startup cache diagnostics must be removed", dirs.startupCache.exists())
                assertFalse(
                    "notification emoji cache must be removed on last-account wipe",
                    dirs.notificationEmoji.exists(),
                )
                assertFalse("staged audit exports must be removed on last-account wipe", dirs.auditExports.exists())
                assertNull(prepareAuditAndDictationLogArchive(context, emptyList(), performanceLogBytes = null))
            } finally {
                DictationDiagnostics.setEnabled(false)
                DmCreationDiagnostics.setEnabled(false)
                dirs.all.forEach { it.deleteRecursively() }
            }
        }

    /** App-private diagnostic and notification-emoji directories checked by last-account wipe tests. */
    private class DeviceDiagnosticDirs(
        val dictation: File,
        val dmCreate: File,
        val performance: File,
        val startupFiles: File,
        val startupCache: File,
        val notificationEmoji: File,
        val auditExports: File,
    ) {
        val all = listOf(dictation, dmCreate, performance, startupFiles, startupCache, notificationEmoji, auditExports)
    }

    /** Resolves the app-private diagnostic and notification-emoji directories under the test context. */
    private fun deviceDiagnosticDirs() =
        DeviceDiagnosticDirs(
            dictation = File(context.noBackupFilesDir, "dictation-diagnostics"),
            dmCreate = File(context.noBackupFilesDir, "dm-create-diagnostics"),
            performance = File(context.filesDir, "diagnostics"),
            startupFiles = File(context.filesDir, "startup_diagnostics"),
            startupCache = File(context.cacheDir, "startup_diagnostics"),
            notificationEmoji = File(context.cacheDir, "notification_emoji"),
            auditExports = File(context.cacheDir, AUDIT_LOG_SHARE_DIRECTORY),
        )

    /** Seeds every device-wide diagnostic store and cached notification emoji directory for wipe assertions. */
    private fun seedDeviceDiagnostics(
        dirs: DeviceDiagnosticDirs,
        session: Int,
    ): File {
        DictationDiagnostics.record("event=session_started session=$session")
        DmCreationInteraction().nextAttempt().record(DmCreationPhase.CREATE, DmCreationOutcome.START)
        dirs.performance.mkdirs()
        File(dirs.performance, "performance-session.log").writeText("schema=2 op=app_start\n")
        dirs.startupFiles.mkdirs()
        File(dirs.startupFiles, "latest.txt").writeText("startup trace")
        dirs.startupCache.mkdirs()
        File(dirs.startupCache, "startup-$session.txt").writeText("startup export")
        dirs.notificationEmoji.mkdirs()
        dirs.auditExports.mkdirs()
        File(dirs.auditExports, "staged.zip").writeText("audit copy")
        return File(dirs.notificationEmoji, "${UUID.randomUUID()}.png").apply { writeBytes(byteArrayOf(1)) }
    }

    /**
     * Startup file store clear and last-account cleanup remove files without following nested symbolic links in
     * either `notification_emoji` or `audit_logs` (#5398).
     */
    @Test
    fun lastAccountCleanupRemovesStartupStoreAndDoesNotFollowSymlinks() =
        runBlocking {
            val outsideDir = File(context.cacheDir, "symlink-target-${System.nanoTime()}").apply { mkdirs() }
            val outsideFile = File(outsideDir, "keep.txt").apply { writeText("must survive") }
            val startupFilesDir = File(context.filesDir, "startup_diagnostics").apply { mkdirs() }
            val notificationEmojiDir = File(context.cacheDir, "notification_emoji").apply { mkdirs() }
            val auditLogsDir = File(context.cacheDir, AUDIT_LOG_SHARE_DIRECTORY).apply { mkdirs() }
            try {
                val store = StartupDiagnosticFileStore(startupFilesDir)
                store.offer("startup-snapshot")
                withTimeout(5_000) {
                    while (!File(startupFilesDir, "latest.txt").isFile) delay(10)
                }
                assertTrue("startup store clear must report removal", store.clear())
                assertFalse("startup store clear must remove directory", startupFilesDir.exists())

                Files.createSymbolicLink(File(notificationEmojiDir, "escape").toPath(), outsideDir.toPath())
                Files.createSymbolicLink(File(auditLogsDir, "escape").toPath(), outsideDir.toPath())
                File(startupFilesDir.apply { mkdirs() }, "latest.txt").writeText("leftover")

                val lastState = appState(accounts = listOf(account(LEAVING)))
                lastState.clearWipedAccountResidue(
                    LEAVING,
                    wipedShareAccount = accountId(LEAVING),
                    knownGroupIds = setOf(GROUP),
                )

                assertFalse("notification_emoji directory must be removed", notificationEmojiDir.exists())
                assertFalse("audit_logs directory must be removed", auditLogsDir.exists())
                assertFalse("startup_diagnostics directory must be removed", startupFilesDir.exists())
                assertTrue("symlink target outside private directory must remain intact", outsideFile.isFile)
            } finally {
                outsideDir.deleteRecursively()
                startupFilesDir.deleteRecursively()
                notificationEmojiDir.deleteRecursively()
                auditLogsDir.deleteRecursively()
            }
        }

    /** A wipe removes the shared legacy entry after saving the choice for the remaining account. */
    @Test
    fun wipePreservesUnimportedAutoReadForAnAccountWithTheSameTrimmedLabel() =
        runBlocking {
            val departing = " $STAYING "
            val legacy = context.getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val group = GROUP.lowercase()
            legacy.edit().putStringSet(READ_ALOUD_ON, setOf("$STAYING|$group")).commit()
            val state = appState(accounts = listOf(account(LEAVING), account(departing), account(STAYING)))
            val survivor = SettingScope.Chat(SettingOwner(STAYING, accountId(STAYING)), group)
            val wiped = SettingScope.Chat(SettingOwner(departing, accountId(departing)), group)
            assertNull(state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, survivor))

            val cleanup = AccountWipeCleanup(departing, shareAccount = null, removed = true)
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))
            assertTrue(state.finishAccountWipeCleanup(cleanup, PrivateShareFiles(context)))

            assertEquals(true, state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, survivor))
            assertNull(state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, wiped))
            assertTrue(legacy.getStringSet(READ_ALOUD_ON, emptySet()).orEmpty().isEmpty())

            state.migrateScopedSettings().getOrThrow()
            assertNull(state.scopedSettings.explicit(TTS_AUTO_READ_SETTING, wiped))
        }

    /** Wiping one account removes its translation overrides and preserves the other account's choices. */
    @Test
    fun wipeDropsTheLeavingAccountsScopedTranslationChoices() =
        runBlocking {
            val state = appState()
            val leaving = checkNotNull(state.settingOwner(LEAVING))
            val staying = checkNotNull(state.settingOwner(STAYING))
            for (owner in listOf(leaving, staying)) {
                val chat = SettingScope.Chat(owner, GROUP)
                assertTrue(state.saveSetting(TRANSLATION_ENABLED_SETTING, chat, true).isSuccess)
                assertTrue(state.saveSetting(TRANSLATION_TARGET_SETTING, SettingScope.Account(owner), "de").isSuccess)
            }
            val shareAccount = accountId(LEAVING)
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))
            state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = true, wipedShareAccount = shareAccount)
            state.clearWipedAccountResidue(LEAVING, wipedShareAccount = shareAccount, knownGroupIds = setOf(GROUP))
            val settings = state.scopedSettings
            assertNull(settings.explicit(TRANSLATION_ENABLED_SETTING, SettingScope.Chat(leaving, GROUP)))
            assertNull(settings.explicit(TRANSLATION_TARGET_SETTING, SettingScope.Account(leaving)))
            assertEquals(true, settings.explicit(TRANSLATION_ENABLED_SETTING, SettingScope.Chat(staying, GROUP)))
            assertEquals("de", settings.explicit(TRANSLATION_TARGET_SETTING, SettingScope.Account(staying)))
        }

    @Test
    fun plainSignOutKeepsChoicesAndSignerBindingButClearsClipboardAndCameraCaptures() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            seed(state, STAYING)
            context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, accountId(LEAVING), Nip55.AMBER_PACKAGE))
            assertTrue(Nip55.saveSignerPackage(context, accountId(STAYING), Nip55.AMBER_PACKAGE))
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            copySensitiveToClipboard(context, "Private key", "nsec1testsecret")
            val originals = outgoingOriginals()
            val leavingCursor = AttachmentRemovalOwner(LEAVING, accountId(LEAVING))
            val stayingCursor = AttachmentRemovalOwner(STAYING, accountId(STAYING))
            state.attachmentRemovalCursors.commit(leavingCursor, "leaving-checkpoint")
            state.attachmentRemovalCursors.commit(stayingCursor, "staying-checkpoint")
            // The order a sign-out runs them in: media first, then the residue that settles the obligation.
            val mediaCleared = state.wipeSignedOutMedia(LEAVING)
            state.clearSignedOutAccountResidue(LEAVING, voiceCleared = mediaCleared)
            assertNull(state.attachmentRemovalCursors.read(leavingCursor))
            assertEquals("staying-checkpoint", state.attachmentRemovalCursors.read(stayingCursor))
            assertFalse(clipboard.hasPrimaryClip())
            assertSeeded(state, LEAVING, present = true)
            assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, accountId(LEAVING)))
            assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, accountId(STAYING)))
            assertEquals(emptyList<File>(), originals.filter(File::exists))
        }

    @Test
    fun wipeAndEmptyReconciliationClearPerAccountAndLegacyExternalSignerBindings() =
        runBlocking {
            context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
            val otherSigner = "com.example.other.signer"
            context.installSigner(otherSigner, byteArrayOf(9, 8, 7))
            val state = appState()
            assertTrue(Nip55.saveSignerPackage(context, accountId(LEAVING), Nip55.AMBER_PACKAGE))
            assertTrue(Nip55.saveSignerPackage(context, accountId(STAYING), otherSigner))
            context
                .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
                .edit()
                .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
                .putString(Nip55.PREFS_KEY_CERTIFICATE, "legacy-pin")
                .commit()

            // Wiping LEAVING while STAYING remains drops only LEAVING's binding.
            state.clearWipedAccountResidue(
                LEAVING,
                wipedShareAccount = accountId(LEAVING),
                knownGroupIds = setOf(GROUP),
            )
            val signerPrefs = context.getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
            assertFalse("${Nip55.PREFS_KEY_PACKAGE_PREFIX}${accountId(LEAVING)}" in signerPrefs.all)
            assertFalse("${Nip55.PREFS_KEY_CERTIFICATE_PREFIX}${accountId(LEAVING)}" in signerPrefs.all)
            assertEquals(otherSigner, Nip55.savedSignerPackage(context, accountId(STAYING)))

            // Reconciling against an empty live inventory clears remaining per-account and legacy global keys.
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(emptyList(), token)
            withTimeout(5_000) {
                while (signerPrefs.all.isNotEmpty()) delay(10)
            }
            assertNull(Nip55.savedSignerPackage(context, accountId(STAYING)))
            assertFalse(Nip55.PREFS_KEY_PACKAGE in signerPrefs.all)
            assertFalse(Nip55.PREFS_KEY_CERTIFICATE in signerPrefs.all)
        }

    /** Plain sign-out and Sign Out & Wipe never wipe an unmarked public key or third-party clipboard copy. */
    @Test
    fun plainSignOutAndWipeLeaveUnmarkedClipboardUntouched() =
        runBlocking {
            val state = appState()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("Public key", "npub1publickeyexample"))
            state.clearSignedOutAccountResidue(LEAVING, voiceCleared = true)
            assertEquals(
                "npub1publickeyexample",
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
            clipboard.setPrimaryClip(ClipData.newPlainText("Other app", "grocery list"))
            state.clearWipedAccountResidue(LEAVING, wipedShareAccount = null, knownGroupIds = setOf(GROUP))
            assertEquals(
                "grocery list",
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        }

    @Test
    fun accountListRetentionDropsAccountsNoLongerOnTheDevice() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            seed(state, STAYING)
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(account(STAYING, signedOut = true)), token)
            withTimeout(5_000) {
                while (mainKeys(LEAVING).any(state.preferences::contains)) delay(10)
                while (chatFolders().all.keys.any { chatFolderAccountFromKey(it) == LEAVING }) delay(10)
                while (vibration().pattern(LEAVING, GROUP) != ConversationVibrationPattern.SYSTEM_DEFAULT) delay(10)
                while (translations().all.keys.any { it.startsWith(translationKey(LEAVING)) }) delay(10)
                while (attachmentIntentStore(context).isAutomaticPaused(LEAVING)) delay(10)
                while (state.localGroupDeleteCleanupJournal.pending().any { it.account == LEAVING }) delay(10)
                while (waves().all.keys.any { it.startsWith(waveKeyPrefix(LEAVING)) }) delay(10)
            }
            // Transient list absence never clears kept-unlinked safety markers; only explicit Sign Out & Wipe does.
            assertSeeded(state, LEAVING, present = false, keptUnlinkedPresent = true)
            // A signed-out account can sign back in, so retention keeps its choices.
            assertSeeded(state, STAYING, present = true)
        }

    @Test
    fun mainPreferenceKeysMatchOnlyTheirExactAccount() {
        val departing = AccountResidueMatch.departing("a:b", accountId = "ab12")
        assertTrue(mainPreferenceAccountKey("collapse_long_messages:a:b:$GROUP", departing))
        assertFalse(mainPreferenceAccountKey("collapse_long_messages:a:b2:$GROUP", departing))
        assertFalse(mainPreferenceAccountKey("collapse_long_messages:a:$GROUP", departing))
        assertTrue(mainPreferenceAccountKey("action_color:a:b:dark", departing))
        assertFalse(mainPreferenceAccountKey("action_color:a:dark", departing))
        assertTrue(mainPreferenceAccountKey("bubble_color_chat:a:b:$GROUP:outgoing", departing))
        assertFalse(mainPreferenceAccountKey("bubble_color_chat:a:b:c:$GROUP:outgoing", departing))
        assertTrue(mainPreferenceAccountKey("bubble_color_global:a:b:dark:outgoing", departing))
        assertFalse(mainPreferenceAccountKey("bubble_color_global:dark:outgoing", departing))
        assertTrue(mainPreferenceAccountKey("media_auto_download_matrix:ab12", departing))
        assertFalse(mainPreferenceAccountKey("media_auto_download_matrix:ab123", departing))
        assertFalse(mainPreferenceAccountKey("media_auto_download_matrix:default", departing))
        assertTrue(mainPreferenceAccountKey("default_disappearing_messages:3:a:b", departing))
        assertFalse(mainPreferenceAccountKey("default_disappearing_messages:4:a:b2", departing))
        assertFalse(mainPreferenceAccountKey("default_disappearing_messages:1:a", departing))
        val retained = AccountResidueMatch.absentFrom(listOf(account(STAYING)))
        assertFalse(mainPreferenceAccountKey("collapse_long_messages:$STAYING:$GROUP", retained))
        assertTrue(mainPreferenceAccountKey("collapse_long_messages:$LEAVING:$GROUP", retained))
        assertFalse(mainPreferenceAccountKey("media_auto_download_matrix:default", retained))
        assertFalse(mainPreferenceAccountKey("bubble_color_global:dark:outgoing", retained))
        assertFalse(mainPreferenceAccountKey("media_auto_download_matrix:${accountId(STAYING)}", retained))
        assertTrue(mainPreferenceAccountKey("media_auto_download_matrix:${accountId(LEAVING)}", retained))
    }

    @Test
    fun lengthPrefixedKeysYieldTheirExactAccount() {
        assertEquals("a:b", lengthPrefixedAccount("3:a:b:group:message", keyPrefix = ""))
        assertEquals("acct", lengthPrefixedAccount("chat:4:acct:group:target", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("global", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("chat:9:acct:group", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("chat:+4:acct:group", keyPrefix = "chat:"))
        assertNull(lengthPrefixedAccount("4:acct", keyPrefix = ""))
    }

    /** Gives [account] one entry in every per-account store. */
    private suspend fun seed(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val folder = checkNotNull(state.chatFolderPreferences.createFolder(account, "Custom-$account"))
        state.chatFolderPreferences.setChatInFolder(account, folder.id, GROUP, included = true)
        state.keepUnlinkedAccount(account)
        vibration().setPattern(account, GROUP, ConversationVibrationPattern.LONG)
        val readAloud = context.getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val readAloudOn = readAloud.getStringSet(READ_ALOUD_ON, emptySet()).orEmpty()
        readAloud.edit().putStringSet(READ_ALOUD_ON, readAloudOn + "$account|$GROUP").commit()
        translations()
            .edit()
            .putBoolean("global", true)
            .putString(translationKey(account), "ON")
            .putString(translationKey(account) + ":target", "de")
            .putString(translationKey(account) + ":outgoing", "fr")
            .commit()
        waves().edit().putBoolean(waveKeyPrefix(account) + "$GROUP:$MESSAGE", true).commit()
        val shortcut = checkNotNull(conversationShortcutId(account, GROUP))
        ConversationNotificationRoutingPreferences(context).set(
            shortcut,
            OverridableConversationNotificationCategory.MENTIONS,
            ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT,
        )
        val main = state.preferences.edit()
        mainKeys(account).forEach { main.putString(it, "1") }
        check(main.putString(MATRIX_DEFAULT, "1").putString(LEGACY_BUBBLE_GLOBAL, "1").commit())
        check(ConversationWidgetConfiguration(context).save(widgetId(account), ConversationWidgetChoice(account)))
        val pendingDelete = PendingLocalGroupDeleteCleanup(account, GROUP, emptyList(), emptySet())
        state.localGroupDeleteCleanupJournal.stage(pendingDelete)
        seedAttachments(account)
        seedNotificationAction(account)
    }

    private fun seedAttachments(account: String) {
        val intents = attachmentIntentStore(context)
        val transfer = transfer(account)
        intents.pauseAutomatic(account)
        intents.suppressAutomatic(transfer)
        intents.setInteractive(transfer, true)
        intents.spendTransientRetry(transfer)
        val work = AttachmentDownloadWorker.buildRequest(transfer, AttachmentDownloadPriority.Automatic)
        manager.enqueue(work).result.get()
        queued[account] = queued[account].orEmpty() + work.id
    }

    private fun seedNotificationAction(account: String) {
        val action = testNotificationAction(NotificationActionKind.REPLY, accountRef = account)
        val sealed = EncryptedNotificationReply(ByteArray(12), ByteArray(32))
        val tagged = NotificationReplyWorker.notificationReplyRequest(action, UUID.randomUUID(), sealed)
        // The previous release wrote the same reply input without an account tag.
        val legacy =
            OneTimeWorkRequestBuilder<NotificationReplyWorker>()
                .setInputData(NotificationReplyWorker.notificationReplyInputData(action, sealed))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        listOf(tagged, legacy).forEach { work ->
            manager.enqueue(work).result.get()
            NotificationActionRetryStore.create(context).recordOperationFailureAttempt(work.id.toString())
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(work.id)
            NotificationReplyCompletionStore.create(context).markCompleted(completionKey)
            queued[account] = queued[account].orEmpty() + work.id
        }
    }

    private fun seedFinishedRecords(account: String) {
        val owner = attachmentIdentityDigest(account)
        NotificationActionRetryStore.create(context, owner).recordOperationFailureAttempt(actionKey(account))
        NotificationReplyCompletionStore.create(context, owner).markCompleted(actionKey(account))
        attachmentIntentStore(context).run {
            setInteractive(transfer(account), true)
            spendTransientRetry(transfer(account))
        }
        NotificationTapTokens.create(context).tokenFor(tapKey(account), account)
        AutomaticAttachmentNetworkWaits
            .get(context)
            .register(transfer(account), MediaAutoDownloadType.Image, NetworkType.UNMETERED)
    }

    private fun assertFinishedRecords(
        account: String,
        present: Boolean,
    ) {
        val retries = NotificationActionRetryStore.create(context).operationFailureCount(actionKey(account))
        assertEquals("action retry for $account", if (present) 1 else 0, retries)
        val replied = NotificationReplyCompletionStore.create(context).isCompleted(actionKey(account))
        assertEquals("reply record for $account", present, replied)
        val intents = attachmentIntentStore(context)
        assertEquals("attachment interactive for $account", present, intents.isInteractive(transfer(account)))
        assertEquals("attachment retry for $account", present, intents.hasSpentTransientRetry(transfer(account)))
        val tapKeys = context.getSharedPreferences("notification_tap_tokens", Context.MODE_PRIVATE).all.keys
        assertEquals("tap token for $account", present, NotificationTapTokens.storageKey(tapKey(account)) in tapKeys)
        val waits = AutomaticAttachmentNetworkWaits.get(context).waiting(account)
        assertEquals("network wait for $account", present, waits.isNotEmpty())
    }

    private fun actionKey(account: String) = "finished-$account"

    private fun tapKey(account: String) = "conversation:$account:$GROUP"

    /** Checks that every per-account store holds [account]'s entry exactly when [present]. */
    private suspend fun assertSeeded(
        state: WhiteNoiseAppState,
        account: String,
        present: Boolean,
        keptUnlinkedPresent: Boolean = present,
    ) {
        val hasFolders =
            state.chatFolderPreferences.secureStore
                .readAllLocked()
                .keys
                .any { chatFolderAccountFromKey(it) == account }
        assertTrue("legacy plaintext chat folders must stay empty", chatFolders().all.isEmpty())
        assertEquals("chat folders on disk for $account", present, hasFolders)
        assertEquals("chat folders in memory for $account", present, account in state.chatFolderPreferences.state.value)
        assertEquals("kept unlinked entry for $account", keptUnlinkedPresent, account in keptUnlinkedAccounts(state))
        val vibrates = vibration().pattern(account, GROUP) == ConversationVibrationPattern.LONG
        assertEquals("vibration for $account", present, vibrates)
        val readAloud = "$account|${GROUP.lowercase()}"
        val liveReadAloud = state.ttsAutoReadPreferences.state.value.overrides
        assertEquals("read aloud for $account", present, readAloud in liveReadAloud)
        val storedReadAloud = TtsAutoReadPreferences(context).state.value.overrides
        assertEquals("stored read aloud for $account", present, readAloud in storedReadAloud)
        val translationKeys = translations().all.keys.filter { it.startsWith(translationKey(account)) }
        assertEquals("translation for $account", if (present) 3 else 0, translationKeys.size)
        val waveKeys = waves().all.keys.filter { it.startsWith(waveKeyPrefix(account)) }
        assertEquals("wave dismissal for $account", if (present) 1 else 0, waveKeys.size)
        mainKeys(account).forEach { key -> assertEquals(key, present, key in state.preferences.all) }
        val widget = ConversationWidgetConfiguration(context).read(widgetId(account))
        assertEquals("widget for $account", present, widget != null)
        val journaled = state.localGroupDeleteCleanupJournal.pending().any { it.account == account }
        assertEquals("local delete journal for $account", present, journaled)
        val intents = attachmentIntentStore(context)
        assertEquals("attachment pause for $account", present, intents.isAutomaticPaused(account))
        assertEquals("attachment cancel for $account", present, intents.isAutomaticSuppressed(transfer(account)))
    }

    private fun assertQueued(
        account: String,
        present: Boolean,
    ) {
        val intents = attachmentIntentStore(context)
        assertEquals("attachment interactive for $account", present, intents.isInteractive(transfer(account)))
        assertEquals("attachment retry for $account", present, intents.hasSpentTransientRetry(transfer(account)))
        val retries = NotificationActionRetryStore.create(context)
        val replies = NotificationReplyCompletionStore.create(context)
        queued.getValue(account).forEach { id ->
            val info = manager.getWorkInfoById(id).get()
            if (present) {
                assertEquals(WorkInfo.State.ENQUEUED, info?.state)
            } else {
                assertNull("pruned work for $account", info)
            }
        }
        val reply = queued.getValue(account).last()
        val retryCount = retries.operationFailureCount(reply.toString())
        assertEquals("action retry for $account", if (present) 1 else 0, retryCount)
        assertEquals(
            "reply record for $account",
            present,
            replies.isCompleted(NotificationReplyWorker.notificationReplyCompletionKey(reply)),
        )
    }

    private fun routed(account: String) =
        ConversationNotificationRoutingPreferences(context).get(
            checkNotNull(conversationShortcutId(account, GROUP)),
            OverridableConversationNotificationCategory.MENTIONS,
        ) != null

    /** A capture and a paste in both the durable folders and the cache folders older builds used. */
    private fun outgoingOriginals(): List<File> =
        OutgoingMediaDirs.originals(context.cacheDir, context.noBackupFilesDir).map { (_, directory) ->
            File(directory.apply { mkdirs() }, "capture_1.jpg").apply { writeText("photo") }
        }

    private fun mainKeys(account: String) =
        listOf(
            "${LongMessageCollapsePreferences.KEY_PREFIX}$account:$GROUP",
            "${AgentMessageTargetPreferences.CHAT_KEY_PREFIX}$account:$GROUP",
            "${ActionColorPreferences.PREFIX}$account:dark",
            "${LegacyBubbleColors.CHAT_PREFIX}$account:$GROUP:outgoing",
            "${LegacyBubbleColors.GLOBAL_PREFIX}$account:dark:outgoing",
            "${AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX}${accountId(account)}",
            checkNotNull(DefaultDisappearingMessagesPreferences.preferenceKey(account)),
        )

    private fun transfer(account: String) = AttachmentTransferRequest(account, GROUP, MESSAGE, attachmentIndex = 0)

    private fun widgetId(account: String) = if (account == LEAVING) 1 else 2

    private fun appState(accounts: List<AccountSummaryFfi> = listOf(account(LEAVING), account(STAYING))) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = accounts,
            activeAccountRef = LEAVING,
        )

    private fun account(
        label: String,
        signedOut: Boolean = false,
    ) = StateRecords.accountSummary(
        label = label,
        accountIdHex = accountId(label),
        signedOut = signedOut,
        running = !signedOut,
    )

    private fun accountId(label: String) =
        label
            .hashCode()
            .toUInt()
            .toString(16)
            .padStart(8, '0')

    private fun chatFolders() = context.getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)

    private fun keptUnlinkedAccounts(state: WhiteNoiseAppState): Set<String> =
        state.preferences.getStringSet("wipe_when_unlinked_kept_accounts", null).orEmpty()

    private fun vibration() = ConversationVibrationPreferences(context)

    private fun translations() = context.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun waves() = context.getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun translationKey(account: String) = "chat:${account.length}:$account:$GROUP"

    private fun waveKeyPrefix(account: String) = "${account.length}:$account:"

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
        const val READ_ALOUD_ON = "overrideOnConversations"
        val MESSAGE = "cd".repeat(32)
        val MATRIX_DEFAULT = "${AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX}default"
        val LEGACY_BUBBLE_GLOBAL = "${LegacyBubbleColors.GLOBAL_PREFIX}dark:outgoing"
    }
}
