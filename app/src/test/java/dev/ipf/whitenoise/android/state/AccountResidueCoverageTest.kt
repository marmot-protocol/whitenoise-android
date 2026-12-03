package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Android preference file is classified for account removal, so a new per-account store cannot ship without a
 * cleanup decision, and the departing account's residue is cleared through one registry (#4620).
 */
class AccountResidueCoverageTest {
    private enum class Cleanup {
        /** Cleared on Sign Out & Wipe and retained by account list through `AccountResidueCleanup.kt`. */
        RESIDUE_REGISTRY,

        /** The store has its own account cleanup on sign-out, wipe or account retention. */
        OWN_ACCOUNT_CLEANUP,

        /** No account-attributable entries: device-wide settings, random tokens or a generic backing store. */
        NOT_ACCOUNT_KEYED,

        /** Account-keyed entries without cleanup yet, tracked as follow-up work. */
        FOLLOW_UP,
    }

    /** Path below the app package -> how the account's entries are removed, and the reason. */
    private val ledger =
        mapOf(
            "amber/Nip55SignerProtocol.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "signer package name only"),
            "audio/AndroidConversationDictationPlatform.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device audio verdicts"),
            "audio/ConversationDictationController.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "disclosure acceptance"),
            "audio/ConversationDictationProviders.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device audio verdicts"),
            "MainActivityWindowTheme.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "window theme"),
            "media/PublicJpegPreviews.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "removeAccount and retainAccounts"),
            "media/SharedPlaintextFiles.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "wipeSharedPlaintext"),
            "media/SharedPlaintextGrantRecovery.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "pending revocations retried"),
            "notifications/BackgroundConnectionPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "notifications/ConversationAlertPreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "clearAccount on wipe"),
            "notifications/ConversationNotificationRouting.kt" to (Cleanup.RESIDUE_REGISTRY to "forgetShortcuts on wipe"),
            "notifications/ConversationVibrationPreferences.kt" to (Cleanup.RESIDUE_REGISTRY to "account|group selections"),
            "notifications/NotificationActionRetryStore.kt" to (Cleanup.RESIDUE_REGISTRY to "cancelled work ids"),
            "notifications/NotificationChannelCleanup.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "channel owners per account"),
            "notifications/NotificationChannelRetention.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "channel owner retention"),
            "notifications/NotificationPreviewPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "notifications/NotificationProfilePreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "retainAccounts"),
            "notifications/NotificationProfileRepeats.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "retainAccounts"),
            "notifications/NotificationProfileTile.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "reads whether any account is active"),
            "notifications/NotificationReplyCompletionStore.kt" to (Cleanup.RESIDUE_REGISTRY to "cancelled reply ids"),
            "notifications/NotificationTapTokens.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "hashed keys, random tokens, LRU cap"),
            "notifications/PinnedConversationTokens.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "revokeAccount"),
            "notifications/ProfileNotificationOverridePreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "clearAccount"),
            "notifications/PushTokenStore.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "pending state cleared on wipe"),
            "notifications/SpokenAudioAlertPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/AccountResidueCleanup.kt" to (Cleanup.RESIDUE_REGISTRY to "the registry itself"),
            "state/AppLanguage.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device language"),
            "state/AppState.kt" to (Cleanup.FOLLOW_UP to "shared main preferences hold some per-account keys"),
            "state/AppStateSignInAlerts.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "signInAlerts.wipe and forget"),
            "state/AttachmentDownloadWorker.kt" to (Cleanup.FOLLOW_UP to "hashed paused-account tokens in main preferences"),
            "state/ChatDisplayPreferences.kt" to (Cleanup.FOLLOW_UP to "per-chat collapse choice in main preferences"),
            "state/ChatFolderPreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "clearAllForAccount"),
            "state/ChatMutePreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "removeAccount on wipe"),
            "state/ConversationDictationPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/DefaultDisappearingMessagesPreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "removeAccount on wipe"),
            "state/DeviceLinkAttemptHistory.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "forget via forgetDeviceLinkState"),
            "state/DeviceLinkOffers.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "retainAccounts"),
            "state/DeviceLinkRepeatedRequests.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "forgetDeviceLinkState"),
            "state/KeystoreSecureStore.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "generic encrypted backing store"),
            "state/MemberMutePreferences.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "clearAccount on wipe and retainAccounts"),
            "state/LinkedDeviceNotices.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "forgetAccount via forgetDeviceLinkState"),
            "state/TtsAutoReadPreferences.kt" to (Cleanup.FOLLOW_UP to "account|group auto-read choices"),
            "state/TtsEnginePreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/TtsMediaMixPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/TtsRatePreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/TtsTimingPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/TtsVoicePreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "state/TtsWarningPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "translation/TranslationPreferences.kt" to (Cleanup.RESIDUE_REGISTRY to "chat:<len>:<account> choices"),
            "ui/BuiltinEmojiSets.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "ui/conversation/WaveHiPreparation.kt" to (Cleanup.RESIDUE_REGISTRY to "<len>:<account> dismissals"),
            "ui/RecentEmojiPreferences.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "device setting"),
            "updates/AppUpdateRepository.kt" to (Cleanup.NOT_ACCOUNT_KEYED to "update check state"),
            "widget/ConversationWidgetConfiguration.kt" to (Cleanup.OWN_ACCOUNT_CLEANUP to "legacy plaintext cleared"),
        )

    /** Registry store -> the call in the cleanup sources that removes its entries. */
    private val registryCalls =
        mapOf(
            "notifications/ConversationNotificationRouting.kt" to "conversationNotificationRouting.forgetShortcuts(",
            "notifications/ConversationVibrationPreferences.kt" to "conversationVibrationPreferences::clearAccount",
            "notifications/NotificationActionRetryStore.kt" to "NotificationActionRetryStore.create(appContext).forget(",
            "notifications/NotificationReplyCompletionStore.kt" to ".forget(ids.map { NotificationReplyWorker.notificationReplyCompletionKey",
            "state/AccountResidueCleanup.kt" to "fun WhiteNoiseAppState.accountResidueStores(",
            "translation/TranslationPreferences.kt" to "lengthPrefixedAccountStore(TRANSLATION_PREFERENCES_NAME, TRANSLATION_CHAT_KEY_PREFIX)",
            "ui/conversation/WaveHiPreparation.kt" to "lengthPrefixedAccountStore(WAVE_DISMISSAL_PREFERENCES_NAME",
        )

    private val cleaner = appModuleSource("$ROOT/state/AccountResidueCleanup.kt")
    private val actionWork = appModuleSource("$ROOT/notifications/NotificationActionAccountWork.kt")
    private val appState = appModuleSource("$ROOT/state/AppState.kt")

    @Test
    fun everyPreferenceFileHasAnAccountCleanupDecision() {
        val root = appModuleFile(ROOT)
        val users =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && "getSharedPreferences(" in it.readText() }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .toSortedSet()

        assertEquals(
            "Classify each new preference file in this ledger; account-keyed stores join accountResidueStores()",
            ledger.keys.toSortedSet(),
            users,
        )
        ledger.forEach { (path, decision) -> assertTrue(path, decision.second.isNotBlank()) }
    }

    @Test
    fun registryStoresAreClearedThroughTheCleaner() {
        val registry = ledger.filterValues { it.first == Cleanup.RESIDUE_REGISTRY }.keys
        assertEquals(registry, registryCalls.keys)
        registryCalls.forEach { (path, call) ->
            assertTrue("$path must be cleared by its registered call", call in cleaner || call in actionWork)
        }
        val stores = cleaner.substringAfter("fun WhiteNoiseAppState.accountResidueStores(").substringBefore("\n\n")
        listOf("conversationVibrationPreferences::retainAccounts", "TRANSLATION_PREFERENCES_NAME", "WAVE_DISMISSAL_PREFERENCES_NAME")
            .forEach { assertTrue(it, it in stores) }
        val translations = appModuleSource("$ROOT/translation/TranslationPreferences.kt")
        assertTrue("getSharedPreferences(\n            TRANSLATION_PREFERENCES_NAME," in translations)
        assertTrue("\"\$TRANSLATION_CHAT_KEY_PREFIX\${account.length}:\$account:\$group\"" in translations)
        val waves = appModuleSource("$ROOT/ui/conversation/WaveHiPreparation.kt")
        assertTrue("getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME," in waves)
    }

    @Test
    fun signOutAndWipeRunTheCleanerAfterChannelCleanup() {
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val wipeCleanup = wipe.indexOf("clearWipedAccountResidue(wipedRef, wipedShareAccount, knownGroupIds)")
        assertTrue(wipeCleanup >= 0)
        // Channel cleanup reads vibration selections to find the account's channels, so it must run first.
        assertTrue(wipe.indexOf("clearRevokedConversationShortcutsForAccount(") in 0 until wipeCleanup)
        assertFalse("purgeWipedAccountSources(" in wipe)

        val signOut = appState.functionBody("finishOwnedSignOutLocked")
        assertTrue("clearSignedOutAccountResidue(account)" in signOut)
        assertFalse("wipeSignedOutMedia(" in signOut)

        val refresh = appState.functionBody("refreshAccountSnapshot")
        assertTrue("scheduleAccountResidueReconciliation(refreshedAccounts, requestToken)" in refresh)
        assertFalse("scheduleDisplayAvatarAccountReconciliation(" in refresh)

        val wiped = cleaner.functionBody("clearWipedAccountResidue")
        listOf("purgeWipedAccountSources(", "accountResidueStores()", "clearPreparedAuditLogShares(", "cancelNotificationActionsFor(")
            .forEach { assertTrue(it, it in wiped) }
        val signedOut = cleaner.functionBody("clearSignedOutAccountResidue")
        listOf("cancelNotificationActionsFor(", "wipeSignedOutMedia(").forEach { assertTrue(it, it in signedOut) }
        val retained = cleaner.functionBody("scheduleAccountResidueReconciliation")
        listOf("scheduleDisplayAvatarAccountReconciliation(", "accountListLifetime.runIfCurrent(", "retainAccounts(")
            .forEach { assertTrue(it, it in retained) }
    }

    @Test
    fun queuedNotificationActionsCarryTheirAccountTag() {
        val root = appModuleFile(ROOT)
        val encoders =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { "NotificationActionWorkData.encode(" in it.readText() }
                .toList()
        assertEquals(3, encoders.size)
        encoders.forEach { file ->
            val source = file.readText()
            val builders = Regex("""OneTimeWorkRequestBuilder<""").findAll(source).count()
            val tagged = Regex("""\.addTag\(notificationActionAccountTag\(action\.target\.accountRef\)\)""").findAll(source).count()
            assertEquals(file.name, builders, tagged)
        }
        val cancel = actionWork.functionBody("cancelAccountNotificationActions")
        listOf("cancelAllWorkByTag(tag)", "getWorkInfosByTag(tag)").forEach { assertTrue(it, it in cancel) }
        assertFalse("pruneWork()" in cancel)
    }

    @Test
    fun sessionPlaintextWipeIncludesCameraCaptures() {
        val media = appModuleSource("$ROOT/media/MediaCacheDirs.kt").functionBody("wipeSessionAttachmentPlaintext")
        assertTrue("MediaCacheDirs.CAMERA" in media)
        val mediaIo = appModuleSource("$ROOT/ui/conversation/media/MediaIo.kt")
        assertFalse("\"camera\"" in mediaIo)
    }

    private companion object {
        const val ROOT = "src/main/java/dev/ipf/whitenoise/android"
    }
}
