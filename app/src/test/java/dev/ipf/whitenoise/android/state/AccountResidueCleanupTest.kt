package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.media.MediaCacheDirs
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
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.translation.TranslationPreferences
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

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
        ConversationWidgetConfiguration.installKeyProvider(fixedKeyProvider(testAesKey(7)))
    }

    @After
    fun restoreKeystore() {
        ConversationWidgetConfiguration.installKeyProvider(null)
        AutomaticAttachmentNetworkWaits.installForTest(null)
        Nip55.clearAllSignerPackages(context)
    }

    private suspend fun WhiteNoiseAppState.wipe(
        account: String,
        shareAccount: String? = null,
    ) = clearWipedAccountResidue(account, wipedShareAccount = shareAccount, knownGroupIds = setOf(GROUP))

    private fun ClipboardManager.firstClipText(): String? = primaryClip?.getItemAt(0)?.text?.toString()

    private fun assertKeyMatches(
        match: AccountResidueMatch,
        vararg cases: Pair<String, Boolean>,
    ) = cases.forEach { (k, expected) -> assertEquals(k, expected, mainPreferenceAccountKey(k, match)) }

    @Test
    fun wipeDropsFinishedRecordsWhoseWorkAnotherWipeAlreadyPruned() =
        runBlocking {
            val waits = AutomaticAttachmentNetworkWaits(VolatileAttachmentInstallerHandoffRecordStore())
            AutomaticAttachmentNetworkWaits.installForTest(waits)
            val state = context.residueAppState(LEAVING, STAYING)
            seedFinishedRecords(LEAVING)
            seedFinishedRecords(STAYING)
            state.wipe(STAYING)
            assertFinishedRecords(STAYING, present = false)
            assertFinishedRecords(LEAVING, present = true)
            state.wipe(LEAVING)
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
            val state = context.residueAppState(LEAVING, STAYING)
            seed(state, LEAVING)
            seed(state, STAYING)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            copySensitiveToClipboard(context, "Private key", "nsec1testsecret")
            val exports = File(context.cacheDir, AUDIT_LOG_SHARE_DIRECTORY).apply { mkdirs() }
            File(exports, "staged.zip").writeText("audit copy")
            val capture = cameraCapture()
            state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = true)
            state.wipe(LEAVING, residueAccountId(LEAVING))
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
            assertFalse(capture.exists())
        }

    @Test
    fun wipeTellsTheOpenTranslationStoreThatChoicesChanged() =
        runBlocking {
            val state = context.residueAppState(LEAVING, STAYING)
            seed(state, LEAVING)
            val translation = TranslationPreferences(context)
            shadowOf(Looper.getMainLooper()).idle()
            val before = translation.changes.value
            state.wipe(LEAVING)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(translation.changes.value > before)
        }

    @Test
    fun plainSignOutKeepsChoicesAndSignerBindingButClearsClipboardAndCameraCaptures() =
        runBlocking {
            val state = context.residueAppState(LEAVING, STAYING)
            seed(state, LEAVING)
            seed(state, STAYING)
            context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, residueAccountId(LEAVING), Nip55.AMBER_PACKAGE))
            assertTrue(Nip55.saveSignerPackage(context, residueAccountId(STAYING), Nip55.AMBER_PACKAGE))
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            copySensitiveToClipboard(context, "Private key", "nsec1testsecret")
            val capture = cameraCapture()
            state.clearSignedOutAccountResidue(LEAVING)
            assertFalse(clipboard.hasPrimaryClip())
            assertSeeded(state, LEAVING, present = true)
            assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, residueAccountId(LEAVING)))
            assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, residueAccountId(STAYING)))
            assertFalse(capture.exists())
        }

    @Test
    fun wipeAndEmptyReconciliationClearPerAccountAndLegacyExternalSignerBindings() =
        runBlocking {
            context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
            val otherSigner = "com.example.other.signer"
            context.installSigner(otherSigner, byteArrayOf(9, 8, 7))
            val state = context.residueAppState(LEAVING, STAYING)
            assertTrue(Nip55.saveSignerPackage(context, residueAccountId(LEAVING), Nip55.AMBER_PACKAGE))
            assertTrue(Nip55.saveSignerPackage(context, residueAccountId(STAYING), otherSigner))
            val signerPrefs = context.privatePrefs(Nip55.PREFS_FILE)
            signerPrefs
                .edit()
                .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
                .putString(Nip55.PREFS_KEY_CERTIFICATE, "legacy-pin")
                .commit()

            state.wipe(LEAVING, residueAccountId(LEAVING))
            assertFalse("${Nip55.PREFS_KEY_PACKAGE_PREFIX}${residueAccountId(LEAVING)}" in signerPrefs.all)
            assertFalse("${Nip55.PREFS_KEY_CERTIFICATE_PREFIX}${residueAccountId(LEAVING)}" in signerPrefs.all)
            assertEquals(otherSigner, Nip55.savedSignerPackage(context, residueAccountId(STAYING)))

            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(emptyList(), token)
            withTimeout(5_000) { while (signerPrefs.all.isNotEmpty()) delay(10) }
            assertNull(Nip55.savedSignerPackage(context, residueAccountId(STAYING)))
            assertFalse(Nip55.PREFS_KEY_PACKAGE in signerPrefs.all)
            assertFalse(Nip55.PREFS_KEY_CERTIFICATE in signerPrefs.all)
        }

    @Test
    fun plainSignOutAndWipeLeaveUnmarkedClipboardUntouched() =
        runBlocking {
            val state = context.residueAppState(LEAVING, STAYING)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("Public key", "npub1publickeyexample"))
            state.clearSignedOutAccountResidue(LEAVING)
            assertEquals("npub1publickeyexample", clipboard.firstClipText())
            clipboard.setPrimaryClip(ClipData.newPlainText("Other app", "grocery list"))
            state.wipe(LEAVING)
            assertEquals("grocery list", clipboard.firstClipText())
        }

    @Test
    fun accountListRetentionDropsAccountsNoLongerOnTheDevice() =
        runBlocking {
            val state = context.residueAppState(LEAVING, STAYING)
            seed(state, LEAVING)
            seed(state, STAYING)
            val token = state.accountListLifetime.advance()
            state.scheduleAccountResidueReconciliation(listOf(residueAccount(STAYING, signedOut = true)), token)
            withTimeout(5_000) {
                while (mainKeys(LEAVING).any(state.preferences::contains)) delay(10)
                while (chatFolders().all.keys.any { chatFolderAccountFromKey(it) == LEAVING }) delay(10)
                while (vibration().pattern(LEAVING, GROUP) != ConversationVibrationPattern.SYSTEM_DEFAULT) delay(10)
                while (translations().all.keys.any { it.startsWith(translationKey(LEAVING)) }) delay(10)
                while (attachmentIntentStore(context).isAutomaticPaused(LEAVING)) delay(10)
                while (state.localGroupDeleteCleanupJournal.pending().any { it.account == LEAVING }) delay(10)
                while (waves().all.keys.any { it.startsWith(waveKeyPrefix(LEAVING)) }) delay(10)
            }
            assertSeeded(state, LEAVING, present = false, keptUnlinkedPresent = true)
            assertSeeded(state, STAYING, present = true)
        }

    @Test
    fun mainPreferenceKeysMatchOnlyTheirExactAccount() {
        assertKeyMatches(
            AccountResidueMatch.departing("a:b", accountId = "ab12"),
            "collapse_long_messages:a:b:$GROUP" to true,
            "collapse_long_messages:a:b2:$GROUP" to false,
            "collapse_long_messages:a:$GROUP" to false,
            "action_color:a:b:dark" to true,
            "action_color:a:dark" to false,
            "bubble_color_chat:a:b:$GROUP:outgoing" to true,
            "bubble_color_chat:a:b:c:$GROUP:outgoing" to false,
            "bubble_color_global:a:b:dark:outgoing" to true,
            "bubble_color_global:dark:outgoing" to false,
            "media_auto_download_matrix:ab12" to true,
            "media_auto_download_matrix:ab123" to false,
            "media_auto_download_matrix:default" to false,
            "default_disappearing_messages:3:a:b" to true,
            "default_disappearing_messages:4:a:b2" to false,
            "default_disappearing_messages:1:a" to false,
        )
        assertKeyMatches(
            AccountResidueMatch.absentFrom(listOf(residueAccount(STAYING))),
            "collapse_long_messages:$STAYING:$GROUP" to false,
            "collapse_long_messages:$LEAVING:$GROUP" to true,
            "media_auto_download_matrix:default" to false,
            "bubble_color_global:dark:outgoing" to false,
            "media_auto_download_matrix:${residueAccountId(STAYING)}" to false,
            "media_auto_download_matrix:${residueAccountId(LEAVING)}" to true,
        )
    }

    @Test
    fun lengthPrefixedKeysYieldTheirExactAccount() {
        assertEquals("a:b", lengthPrefixedAccount("3:a:b:group:message", keyPrefix = ""))
        assertEquals("acct", lengthPrefixedAccount("chat:4:acct:group:target", keyPrefix = "chat:"))
        listOf("global" to "chat:", "chat:9:acct:group" to "chat:", "chat:+4:acct:group" to "chat:", "4:acct" to "")
            .forEach { (key, prefix) -> assertNull(lengthPrefixedAccount(key, keyPrefix = prefix)) }
    }

    private suspend fun seed(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val folder = checkNotNull(state.chatFolderPreferences.createFolder(account, "Custom-$account"))
        state.chatFolderPreferences.setChatInFolder(account, folder.id, GROUP, included = true)
        state.keepUnlinkedAccount(account)
        vibration().setPattern(account, GROUP, ConversationVibrationPattern.LONG)
        state.ttsAutoReadPreferences.setConversationOverride(account, GROUP, TtsAutoReadOverride.ON)
        val tKey = translationKey(account)
        translations()
            .edit()
            .putBoolean("global", true)
            .putString(tKey, "ON")
            .putString("$tKey:target", "de")
            .putString("$tKey:outgoing", "fr")
            .commit()
        waves().edit().putBoolean(waveKeyPrefix(account) + "$GROUP:$MESSAGE", true).commit()
        val shortcut = checkNotNull(conversationShortcutId(account, GROUP))
        val mentions = OverridableConversationNotificationCategory.MENTIONS
        ConversationNotificationRoutingPreferences(context)
            .set(shortcut, mentions, ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT)
        val main = state.preferences.edit()
        mainKeys(account).forEach { main.putString(it, "1") }
        check(main.putString(MATRIX_DEFAULT, "1").putString(LEGACY_BUBBLE_GLOBAL, "1").commit())
        check(ConversationWidgetConfiguration(context).save(widgetId(account), ConversationWidgetChoice(account)))
        val entry = PendingLocalGroupDeleteCleanup(account, GROUP, emptyList(), emptySet())
        state.localGroupDeleteCleanupJournal.stage(entry)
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
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val legacy =
            OneTimeWorkRequestBuilder<NotificationReplyWorker>()
                .setInputData(NotificationReplyWorker.notificationReplyInputData(action, sealed))
                .setConstraints(constraints)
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
        val tapKeys = context.privatePrefs("notification_tap_tokens").all.keys
        assertEquals("tap token for $account", present, NotificationTapTokens.storageKey(tapKey(account)) in tapKeys)
        val hasWaits = AutomaticAttachmentNetworkWaits.get(context).waiting(account).isNotEmpty()
        assertEquals("network wait for $account", present, hasWaits)
    }

    private fun actionKey(account: String) = "finished-$account"

    private fun tapKey(account: String) = "conversation:$account:$GROUP"

    private suspend fun assertSeeded(
        state: WhiteNoiseAppState,
        account: String,
        present: Boolean,
        keptUnlinkedPresent: Boolean = present,
    ) {
        val folderKeys =
            state.chatFolderPreferences.secureStore
                .readAllLocked()
                .keys
        assertTrue("legacy plaintext chat folders must stay empty", chatFolders().all.isEmpty())
        val hasFolders = folderKeys.any { chatFolderAccountFromKey(it) == account }
        assertEquals("chat folders on disk for $account", present, hasFolders)
        assertEquals("chat folders in memory for $account", present, account in state.chatFolderPreferences.state.value)
        assertEquals("kept unlinked entry for $account", keptUnlinkedPresent, account in keptUnlinkedAccounts(state))
        val vibrates = vibration().pattern(account, GROUP) == ConversationVibrationPattern.LONG
        assertEquals("vibration for $account", present, vibrates)
        val memAuto = state.ttsAutoReadPreferences.overrideFor(account, GROUP) != null
        val diskAuto = TtsAutoReadPreferences(context).overrideFor(account, GROUP) != null
        assertEquals("read aloud for $account", present, memAuto)
        assertEquals("stored read aloud for $account", present, diskAuto)
        val translationCount = translations().all.keys.count { it.startsWith(translationKey(account)) }
        assertEquals("translation for $account", if (present) 3 else 0, translationCount)
        val waveCount = waves().all.keys.count { it.startsWith(waveKeyPrefix(account)) }
        assertEquals("wave dismissal for $account", if (present) 1 else 0, waveCount)
        mainKeys(account).forEach { key -> assertEquals(key, present, key in state.preferences.all) }
        val widgetPresent = ConversationWidgetConfiguration(context).read(widgetId(account)) != null
        assertEquals("widget for $account", present, widgetPresent)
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
        val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(reply)
        assertEquals("reply record for $account", present, replies.isCompleted(completionKey))
    }

    private fun routed(account: String) =
        ConversationNotificationRoutingPreferences(context).get(
            checkNotNull(conversationShortcutId(account, GROUP)),
            OverridableConversationNotificationCategory.MENTIONS,
        ) != null

    private fun cameraCapture() =
        File(File(context.cacheDir, MediaCacheDirs.CAMERA).apply { mkdirs() }, "capture_1.jpg")
            .apply { writeText("photo") }

    private fun mainKeys(account: String) =
        listOf(
            "${LongMessageCollapsePreferences.KEY_PREFIX}$account:$GROUP",
            "${AgentMessageTargetPreferences.CHAT_KEY_PREFIX}$account:$GROUP",
            "${ActionColorPreferences.PREFIX}$account:dark",
            "${BubbleColorPreferences.CHAT_PREFIX}$account:$GROUP:outgoing",
            "${BubbleColorPreferences.GLOBAL_PREFIX}$account:dark:outgoing",
            "${AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX}${residueAccountId(account)}",
            checkNotNull(DefaultDisappearingMessagesPreferences.preferenceKey(account)),
        )

    private fun transfer(account: String) = AttachmentTransferRequest(account, GROUP, MESSAGE, attachmentIndex = 0)

    private fun widgetId(account: String) = if (account == LEAVING) 1 else 2

    private fun chatFolders() = context.privatePrefs("whitenoise.chat_folders")

    private fun keptUnlinkedAccounts(state: WhiteNoiseAppState): Set<String> =
        state.preferences.getStringSet("wipe_when_unlinked_kept_accounts", null).orEmpty()

    private fun vibration() = ConversationVibrationPreferences(context)

    private fun translations() = context.privatePrefs(TRANSLATION_PREFERENCES_NAME)

    private fun waves() = context.privatePrefs(WAVE_DISMISSAL_PREFERENCES_NAME)

    private fun translationKey(account: String) = "chat:${account.length}:$account:$GROUP"

    private fun waveKeyPrefix(account: String) = "${account.length}:$account:"

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val GROUP = "ab".repeat(32)
        val MESSAGE = "cd".repeat(32)
        val MATRIX_DEFAULT = "${AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX}default"
        val LEGACY_BUBBLE_GLOBAL = "${BubbleColorPreferences.GLOBAL_PREFIX}dark:outgoing"
    }
}
