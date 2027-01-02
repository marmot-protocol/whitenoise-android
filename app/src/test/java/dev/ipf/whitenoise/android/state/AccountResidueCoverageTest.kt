package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.media.REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Android preference file, every key prefix written to a shared preference file and every app-private
 * directory is classified for account removal, so a new per-account store cannot ship without a cleanup decision.
 * The departing account's residue is cleared through one registry, `accountResidueStores()` (#4620).
 */
class AccountResidueCoverageTest {
    internal sealed interface Decision {
        /** Cleared by [call] in `accountResidueStores()` or in the residue cleaner's wipe-only steps. */
        data class Registry(
            val call: String,
        ) : Decision

        /** Cleared by the store's own account cleanup, which calls [call]. */
        data class Own(
            val call: String,
        ) : Decision

        /** Holds nothing keyed by or naming an account, for [reason]. */
        data class Device(
            val reason: String,
        ) : Decision

        /** Opened by several stores, so each key prefix written to it is classified in [keyPrefixes]. */
        data object ByKey : Decision

        /** Written only to the store's own preference [file], whose decision covers it. */
        data class OwnFile(
            val file: String,
        ) : Decision

        /** A main-preference key prefix that `mainPreferenceAccountKey` matches by account. */
        data object MainKey : Decision

        /** A cache directory that `wipeSessionAttachmentPlaintext` deletes when the session is retired. */
        data object SessionPlaintext : Decision
    }

    /** Resolved preference or encrypted-store file name -> decision. */
    internal val preferenceFiles: Map<String, Decision> =
        mapOf(
            "amber_signer_prefs" to Decision.Registry("Nip55.removeAccountBindings("),
            "chat_upgrade_resources.keystore" to Decision.Own("resources.remove(remove)"),
            "conversation_widget_choices" to
                Decision.Registry("ConversationWidgetConfiguration(appContext).removeAccounts("),
            "conversation_widget_choices.keystore" to
                Decision.Registry("ConversationWidgetConfiguration(appContext).removeAccounts("),
            "darkmatter_app_updates" to Decision.Device("update check state"),
            "device_link_request_history" to Decision.Registry("deviceLinkRequests.removeAccounts("),
            "friends_on_marmot_requests" to Decision.Own("requests.write(scope, null)"),
            "missed_device_links" to Decision.Registry("deviceLinkRequests.removeAccounts("),
            "notification_tap_tokens" to Decision.Registry("NotificationTapTokens.create(appContext).removeAccounts("),
            "pinned_conversation_token_verifiers" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "pinned_conversation_tokens" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "pinned_conversation_tokens.keystore" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "review_demo_receipt_secure_v1" to
                Decision.Device("one Developer Tools demo checkpoint, checked against the accounts"),
            "shared_plaintext_wipe" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "sign_in_alerts" to Decision.Registry("signInAlerts.removeAccounts("),
            "translation_choices" to Decision.Registry("removeLegacyTranslationChoices(match, current)"),
            "tts_timing_preferences" to Decision.Device("speech timing setting"),
            "whitenoise" to Decision.ByKey,
            "whitenoise.app_lock.keystore" to Decision.Device("app lock setting"),
            "whitenoise.attachment_installer_handoff.keystore" to Decision.Registry("consumeInstallerHandoff"),
            "whitenoise.attachment_network_waits.keystore" to
                Decision.Registry("AutomaticAttachmentNetworkWaits.get(appContext).forgetAccounts("),
            "whitenoise.chat_folders" to Decision.Registry("chatFolderPreferences.removeAccounts("),
            "whitenoise.chat_folders.keystore" to Decision.Registry("chatFolderPreferences.removeAccounts("),
            "whitenoise.chat_mute" to Decision.Registry("chatMutePreferences.removeAccounts("),
            "whitenoise.composer_dictation" to Decision.Device("dictation setting"),
            "whitenoise.contact_details.keystore" to Decision.Registry("contactPictureStore.removeAccounts("),
            "whitenoise.conversation_alerts" to Decision.Own("conversationAlertPreferences.clearAccount("),
            "whitenoise.conversation_channel_owners" to Decision.Own("deleteAccountNotificationChannels("),
            "whitenoise.conversation_notification_routing" to
                Decision.Registry("conversationNotificationRouting.forgetShortcuts("),
            "whitenoise.conversation_vibration" to
                Decision.Registry("conversationVibrationPreferences.removeAccounts("),
            "whitenoise.device_link_offers" to
                Decision.Registry("DeviceLinkOffers.shared(appContext).removeAccounts("),
            "whitenoise.document_save_destination" to Decision.Device("document save destination setting"),
            "whitenoise.drafts.keystore" to Decision.Registry("legacyDraftMigrationSource.removeAccounts("),
            "whitenoise.hidden_messages.keystore" to Decision.Registry("removeHiddenMessagesForAccounts("),
            "whitenoise.known_agent_accounts" to Decision.Registry("knownAgentAccountsStore.removeAccounts("),
            "whitenoise.linked_device_notices" to
                Decision.Registry("LinkedDeviceNotices.shared(appContext).removeAccounts("),
            "whitenoise.lookalike_dismissals" to
                Decision.Registry("lookalikeDismissalPreferences.removeAccounts("),
            "whitenoise.member_mute" to Decision.Registry("memberMutePreferences.removeAccounts("),
            "whitenoise.member_mute.keystore" to Decision.Registry("memberMutePreferences.removeAccounts("),
            "whitenoise.my_agents" to Decision.Registry("myAgentsStore.removeAccounts("),
            "whitenoise.notification_action_retries" to
                Decision.Registry("NotificationActionRetryStore.create(appContext).removeAccounts("),
            "whitenoise.notification_profile_repeats" to Decision.Own("notificationProfileRepeats.retainAccounts("),
            "whitenoise.notification_profiles" to Decision.Registry("notificationProfiles.removeAccounts("),
            "whitenoise.notification_profiles.keystore" to Decision.Registry("notificationProfiles.removeAccounts("),
            "whitenoise.notification_replies" to
                Decision.Registry("NotificationReplyCompletionStore.create(appContext).removeAccounts("),
            "whitenoise.photo_editor_sessions" to Decision.Own("editorSessionStore.removeAccount(wipedRef)"),
            "whitenoise.photo_editor_source_records" to Decision.Own("editorSourceStore::reconcile"),
            "whitenoise.profile_notification_overrides" to Decision.Own("profileNotificationOverrides.clearAccount("),
            PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME to Decision.Own("publicJpegPreviewPreferences.removeAccount(id)"),
            REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME to Decision.Own("remoteGiphyAutoLoadPreferences.removeAccount(id)"),
            "whitenoise.push.safety" to Decision.Device("import and quarantine flags of the legacy push stores"),
            "whitenoise.push.tokens.keystore" to Decision.Own("pushTokenStore.clearPendingDisable(wipedRef)"),
            "whitenoise.tts_auto_read" to Decision.Registry("ttsAutoReadPreferences.removeAccounts("),
            "whitenoise.tts_engine" to Decision.Device("speech engine setting"),
            "whitenoise.tts_media_mix" to Decision.Device("speech mixing setting"),
            "whitenoise.tts_rate" to Decision.Device("speech rate setting"),
            "whitenoise.tts_voice" to Decision.Device("speech voice setting"),
            "whitenoise.wave_dismissals" to
                Decision.Registry("lengthPrefixedAccountStore(WAVE_DISMISSAL_PREFERENCES_NAME"),
            "whitenoise_ui" to Decision.Device("emoji sets and recent emoji"),
        )

    /** `path|argument` of an opener whose file name is a parameter -> where the names come from. */
    private val forwarders =
        mapOf(
            "media/editor/EditorStorePersistence.kt|fileName" to "the editor stores' own constant names",
            "notifications/PushTokenStore.kt|source" to
                "legacy push stores, imported into the keystore store and deleted",
            "state/AccountResidueStores.kt|preferencesName" to "the registry opening registered stores",
            "media/PerAccountConsentPreferences.kt|fileName" to
                "the consent store factories, which pass their named constants",
            "state/AttachmentInstallerHandoffRecordStore.kt|fileName" to
                "callers' constant names or the declared default",
            "state/KeystoreSecureStore.kt|fileName" to "the encrypted store's backing file, named by each caller",
            "state/ScopedSettingsLegacyFiles.kt|file" to
                "the legacy file a scoped-settings migration names by constant",
        )

    /**
     * Key prefix written to a shared preference file -> decision. Keys without
     * a dynamic part cannot name an account.
     */
    private val keyPrefixes: Map<String, Decision> =
        mapOf(
            ":conv:" to Decision.Device("notification channel id infix, not a preference key"),
            ":vibration:" to Decision.Device("notification channel id marker, not a preference key"),
            "abandoned_" to Decision.OwnFile("whitenoise.notification_replies"),
            "abandoned_outcome_" to Decision.OwnFile("whitenoise.notification_replies"),
            "account." to Decision.OwnFile("pinned_conversation_tokens"),
            "action_color:" to Decision.MainKey,
            "action|" to Decision.OwnFile("notification_tap_tokens"),
            "agent_message_target_chat:" to Decision.MainKey,
            "attachment_download_" to Decision.Device("WorkManager unique name, not a preference key"),
            "attachment_download_account_" to Decision.Registry("attachmentAccountTag(accountRef)"),
            "attachment_download_auto_account_" to Decision.Registry("attachmentAutomaticAccountTag(accountRef)"),
            "attachment_download_identity_" to Decision.Registry("ATTACHMENT_IDENTITY_TAG_PREFIX"),
            "attachment_policy_enforced:" to Decision.MainKey,
            "bubble_color_chat:" to Decision.MainKey,
            "bubble_color_global:" to Decision.MainKey,
            "cf:" to Decision.OwnFile("whitenoise.chat_folders"),
            "client_token_" to Decision.OwnFile("whitenoise.notification_replies"),
            "collapse_long_messages:" to Decision.MainKey,
            "committed_message_id_" to Decision.OwnFile("whitenoise.notification_replies"),
            "completed_" to Decision.OwnFile("whitenoise.notification_replies"),
            "contact_nickname:" to Decision.Registry("contactPictureStore.removeAccounts("),
            "contact_notes:" to Decision.Registry("contactPictureStore.removeAccounts("),
            "contact_picture:" to Decision.Registry("contactPictureStore.removeAccounts("),
            "conversation-" to Decision.Device("conversation shortcut id prefix, not a preference key"),
            "default_disappearing_messages:" to Decision.MainKey,
            "failure_count_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "group." to Decision.OwnFile("pinned_conversation_tokens"),
            "hidden_messages:" to Decision.Registry("removeHiddenMessagesForAccounts("),
            "known_agent_accounts." to Decision.OwnFile("whitenoise.known_agent_accounts"),
            "lock_started_at_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "media_auto_download_matrix:" to Decision.MainKey,
            "my_agents." to Decision.OwnFile("whitenoise.my_agents"),
            "notification_action_account_" to Decision.Registry("cancelAccountNotificationActions("),
            // The account digest each action record and tap token carries, removed with its record.
            "owner_" to Decision.Registry("NotificationActionRetryStore.create(appContext).removeAccounts("),
            "post_link." to Decision.OwnFile("whitenoise.linked_device_notices"),
            "private_key_reminder." to Decision.Own("privateKeyReminders.forget(accountIdHex)"),
            "profile_messages_v1:" to Decision.Device("notification channel id prefix, not a preference key"),
            "ready_until." to Decision.OwnFile("whitenoise.linked_device_notices"),
            "recovery_message_id_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_scope_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_sequence_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_timeline_at_" to Decision.OwnFile("whitenoise.notification_replies"),
            "repair.rotation." to Decision.Registry("DeviceLinkOffers.shared(appContext).removeAccounts("),
            "review-demo:" to Decision.Device("Developer Tools demo run token"),
            "sign_up_profile_pending." to Decision.Own("signUpProfileDelivery.forget(accountIdHex)"),
            // Scoped settings: every account and chat key carries its owner, removed by owner.
            "ss1:" to Decision.Registry("scopedSettings.removeOwners"),
            "stage." to Decision.OwnFile("whitenoise.device_link_offers"),
            "started_" to Decision.OwnFile("whitenoise.notification_replies"),
            "tap_" to Decision.OwnFile("notification_tap_tokens"),
            "tap_time_" to Decision.OwnFile("notification_tap_tokens"),
            "touched_at_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "voice." to Decision.OwnFile("whitenoise.tts_voice"),
            "wide_group_messages_chat:" to Decision.MainKey,
        )

    /** `base/name` of an app-private file or directory -> decision. */
    private val directories: Map<String, Decision> =
        mapOf(
            "cacheDir/audit_logs" to Decision.Registry("clearAuditAndDictationLogShares("),
            "cacheDir/camera" to Decision.SessionPlaintext,
            "cacheDir/composer_paste" to Decision.SessionPlaintext,
            "cacheDir/composer_paste/native_drafts" to Decision.SessionPlaintext,
            "cacheDir/decrypted-media" to Decision.Own("clearMediaDiskCaches("),
            "cacheDir/display-avatars-v1" to Decision.Own("displayAvatars.clearAccount(wipedAccountRef)"),
            "cacheDir/display-thumbnails-v1" to Decision.Own("clearMediaDiskCaches("),
            "cacheDir/document_reader" to Decision.SessionPlaintext,
            "cacheDir/media-decoder-input" to Decision.Device("decoder input deleted after each decode"),
            "cacheDir/nostr_video" to Decision.SessionPlaintext,
            "cacheDir/notification_emoji" to Decision.Registry("clearNotificationEmojiArtwork("),
            "cacheDir/shared_media" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "cacheDir/startup_diagnostics" to Decision.Registry("StartupDiagnostics.clear("),
            "cacheDir/transcripts" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "cacheDir/upload_sources" to Decision.SessionPlaintext,
            "cacheDir/video_attachments" to Decision.SessionPlaintext,
            "cacheDir/voice_attachments" to Decision.SessionPlaintext,
            "dataDir/shared_prefs" to Decision.Device("legacy preference files read once for import"),
            "filesDir/Marmot" to Decision.Device("native runtime root; the native account wipe removes the account"),
            "filesDir/diagnostics" to Decision.Registry("PerformanceDiagnostics.clearStoredLog("),
            "filesDir/emoji" to Decision.Device("the device's custom emoji images"),
            "filesDir/media-containment-canary" to Decision.Device("debug sandbox canary file"),
            "filesDir/startup_diagnostics" to Decision.Registry("StartupDiagnostics.clear("),
            "noBackupFilesDir/account-wipe-cleanup" to
                Decision.Own("settleAccountWipeJournal("),
            "noBackupFilesDir/contact-pictures" to Decision.Registry("contactPictureStore.removeAccounts("),
            "noBackupFilesDir/dictation-diagnostics" to Decision.Registry("DictationDiagnostics.wipe("),
            "noBackupFilesDir/display_avatars_dek_v1.bin" to Decision.Device("wrapping key of the avatar cache"),
            "noBackupFilesDir/dm-create-diagnostics" to Decision.Registry("DmCreationDiagnostics.wipe("),
            "noBackupFilesDir/inbound-share-files" to Decision.Own("shareFiles.leases.releaseAccount(account)"),
            "noBackupFilesDir/local-group-delete-cleanup" to Decision.Registry("localGroupDeleteCleanupJournal.run {"),
            "noBackupFilesDir/outgoing_media" to Decision.Own("deleteDepartingOutgoingMedia("),
            "noBackupFilesDir/pending-forward-requests" to
                Decision.Own("forwardRequestPersistence.removeForAccount(wipedAccountRef)"),
            "noBackupFilesDir/pending-share-requests" to Decision.Device("one inbound share awaiting a destination"),
            "noBackupFilesDir/photo-editor-sources" to Decision.Own("editorSourceStore::reconcile"),
            "noBackupFilesDir/photo-editor-sources-v2" to Decision.Own("editorSourceStore::reconcile"),
            "noBackupFilesDir/photo_editor_sources_dek_v1.bin" to Decision.Own("editorSourceStore.clearIfUnused()"),
            "noBackupFilesDir/voice-draft-evictions" to Decision.Own("voiceDraftEvictions.completeAccount(account)"),
            "noBackupFilesDir/voice-drafts" to Decision.Own("voiceNotes.purgeAccountDrafts(account)"),
        )

    /** `path|argument` of an app-private path built from a variable -> what it names. */
    private val dynamicDirectories =
        mapOf(
            "media/DiskByteCache.kt|hashed" to "an entry inside the disk cache's own root",
            "media/SharedPlaintextFiles.kt|name" to "the shared and transcript directories classified above",
            "state/AppStateMediaCaches.kt|wrappedName" to "the wrapping keys of the encrypted disk caches",
            "state/ManageStorageCaches.kt|it" to "the temporary attachment directories classified above",
            "state/ManageStorageCaches.kt|name" to "the temporary attachment directories classified above",
            "ui/conversation/media/MediaIo.kt|name" to "the shared and playback directories classified above",
        )

    @Test
    fun everyPreferenceFileHasAnAccountCleanupDecision() {
        val unresolved = openings.filter { it.name == null }.mapTo(sortedSetOf()) { "${it.path}|${it.argument}" }
        assertEquals(
            "Name each new preference file with a constant, or list its forwarder",
            forwarders.keys.toSortedSet(),
            unresolved,
        )
        assertEquals(
            "Classify each new preference file; account-keyed stores join accountResidueStores()",
            preferenceFiles.keys.toSortedSet(),
            openings.mapNotNullTo(sortedSetOf()) { it.name },
        )
        assertEquals(setOf("whitenoise"), preferenceFiles.filterValues { it == Decision.ByKey }.keys)
        assertEvidence(preferenceFiles)
    }

    @Test
    fun everySharedPreferenceKeyPrefixHasAnAccountCleanupDecision() {
        val shared = openings.filter { preferenceFiles[it.name] == Decision.ByKey }.mapTo(mutableSetOf()) { it.path }
        // A store that also opens its own file still has every key it writes classified, because the preferences it
        // receives may be the shared file.
        val injected =
            sources
                .filter { (path, text) ->
                    val receivesOnly = INJECTED.containsMatchIn(text) && openings.none { it.path == path }
                    PARAMETER.containsMatchIn(text) || receivesOnly
                }.keys
        val discovered = (shared + injected).flatMapTo(sortedSetOf()) { keyPrefixesIn(it) }
        assertEquals(
            "Classify each new dynamic preference key prefix; account keys join accountResidueStores()",
            keyPrefixes.keys.toSortedSet(),
            discovered,
        )
        assertEquals(
            MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES.keys +
                AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX +
                DefaultDisappearingMessagesPreferences.KEY_PREFIX,
            keyPrefixes.filterValues { it == Decision.MainKey }.keys,
        )
        assertEvidence(keyPrefixes)
    }

    @Test
    fun everyAppPrivateDirectoryHasAnAccountCleanupDecision() {
        val found = sources.flatMap { (path, text) -> DIRECTORY.findAll(text).map { path to it } }
        val dynamic = found.filter { (path, match) -> resolve(path, directoryArgument(match)) == null }
        assertEquals(
            "Name each new app directory with a constant, or explain the variable",
            dynamicDirectories.keys.toSortedSet(),
            dynamic.mapTo(sortedSetOf()) { (path, match) -> "$path|${directoryArgument(match).trim()}" },
        )
        val named =
            (found - dynamic.toSet()).mapTo(sortedSetOf()) { (path, match) ->
                "${directoryBase(match)}/${resolve(path, directoryArgument(match))}"
            }
        assertEquals(
            "Classify each new app directory; account data joins accountResidueStores()",
            directories.keys.toSortedSet(),
            named,
        )
        val session = sessionPlaintextDirectories()
        directories.filterValues { it == Decision.SessionPlaintext }.keys.forEach { key ->
            assertTrue(key, key.substringAfter('/').substringBefore('/') in session)
        }
        assertEvidence(directories)
    }

    /**
     * AppState runs the cleaners: wipe after channel cleanup, which reads vibration selections and the delete journal
     * to find the account's channels, plain sign-out, and each accepted account list. `AccountResidueCleanupTest` calls
     * the cleaners directly, so no behavior test fails when one of these hops is dropped.
     */
    @Test
    fun appStateRunsTheCleanersAfterChannelCleanup() {
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val wipeCleanup = wipe.indexOf("clearWipedAccountResidue(wipedRef, wipedShareAccount, knownGroupIds)")
        assertTrue(wipeCleanup >= 0)
        assertTrue(wipe.indexOf("clearRevokedConversationShortcutsForAccount(") in 0 until wipeCleanup)
        assertTrue(
            "clearSignedOutAccountResidue(account, voiceCleared)" in
                appState.functionBody("finishOwnedSignOutLocked"),
        )
        assertTrue(
            "scheduleAccountResidueReconciliation(refreshedAccounts, requestToken)" in
                appState.functionBody("refreshAccountSnapshot"),
        )
    }

    /**
     * Cleaner steps no behavior test catches by assertion when dropped: the wipe purges the account's sources, plain
     * sign-out cancels its notification actions, and retention keeps the avatar sweep, the wipe-cleanup retry, the
     * absent-account removal under the account-list fence and the empty-device routing clear.
     * `AccountResidueCleanupTest` owns the remaining steps and their order.
     */
    @Test
    fun cleanersKeepTheirUntestedSteps() {
        val wipeBody = cleaner.functionBody("clearWipedAccountResidue")
        assertTrue("clearOwnedSensitiveClipboard(" in wipeBody)
        assertTrue("purgeWipedAccountSources(" in wipeBody)
        assertTrue("removeKeptUnlinkedAccounts(" in wipeBody)
        assertTrue("clearPreparedAuditLogShares(" in wipeBody)
        assertTrue("clearLastAccountDeviceResidue(" in wipeBody)
        val lastAccountBody = cleaner.functionBody("clearLastAccountDeviceResidue")
        listOf(
            "clearAuditAndDictationLogShares(",
            "DictationDiagnostics.wipe(",
            "DmCreationDiagnostics.wipe(",
            "PerformanceDiagnostics.clearStoredLog(",
            "StartupDiagnostics.clear(",
            "clearNotificationEmojiArtwork(",
        ).forEach { assertTrue(it, it in lastAccountBody) }
        val signOutBody = cleaner.functionBody("clearSignedOutAccountResidue")
        assertTrue("clearOwnedSensitiveClipboard(" in signOutBody)
        assertTrue("cancelNotificationActionsFor(" in signOutBody)
        assertFalse(
            "list-absence reconciliation must never clear kept-unlinked safety markers",
            "removeKeptUnlinkedAccounts(" in sources.getValue("state/AccountResidueStores.kt"),
        )
        val retained = cleaner.functionBody("scheduleAccountResidueReconciliation")
        assertFalse("removeKeptUnlinkedAccounts(" in retained)
        listOf(
            "scheduleDisplayAvatarAccountReconciliation(",
            "retryAccountWipeCleanup(accounts, accountListToken)",
            "accountListLifetime.runIfCurrent(accountListToken) { store.removeAccounts(absent) }",
            "conversationNotificationRouting.forgetAll()",
            "clearNotificationEmojiArtwork(appContext)",
            "reconcilePendingLastAccountDeviceResidue(",
        ).forEach { assertTrue(it, it in retained) }
    }

    /**
     * Wipe receipt steps no behavior test catches by assertion through the production call site: the cleanup record
     * is durable before native removal, a refused wipe disarms it, the media wipe finishes cleanup as a confirmed
     * removal, a recorded wipe forgets an unrecorded removal, cleanup reads its record first and checks its
     * account-list fence under the lock, the retry confirms removal and passes that fence, activation and the wipe's
     * successor both run the cleanup gate, and a foreign share URI counts as deleted.
     * `AccountWipePrivateCleanupTest` and `AccountWipeShareCleanupFaultTest` own the rest of the receipt by behavior.
     */
    @Test
    fun wipeCleanupKeepsItsUntestedSteps() {
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val prepare = wipe.indexOf("prepareAccountWipeCleanup(wipedRef, wipedShareAccount, retireSession)")
        assertTrue(
            "the cleanup record must be durable before native removal",
            prepare in 0 until wipe.indexOf("wipeAccountAndPurgeVoiceDrafts(wipedRef)"),
        )
        assertTrue("discardRejectedAccountWipeCleanup(wipedRef, retireSession)" in wipe)
        val media = sources.getValue("state/AppStateMediaWipe.kt").functionBody("wipeDecryptedMediaFromDisk")
        assertTrue("AccountWipeCleanup(wipedAccountRef, wipedShareAccount, removed = true)" in media)
        val cleanup = sources.getValue("state/AccountWipePrivateCleanup.kt")
        val prepareBody = cleanup.functionBody("prepareAccountWipeCleanup")
        val afterJournalWrite = prepareBody.substringAfter("if (recorded) {", "").substringBefore('}')
        assertTrue("unrecordedAccountWipeRemovals -= accountRef" in afterJournalWrite)
        val drafts = cleanup.functionBody("finishAccountWipeCleanup")
        assertTrue("journal.pendingFor(cleanup.account)" in drafts)
        // The retry confirms removal and passes its account-list fence, which is checked under the cleanup lock.
        assertTrue(drafts.indexOf("if (!stillCurrent()) return@withLock false") in 0 until drafts.indexOf("journal"))
        val retry = cleanup.functionBody("retryAccountWipeCleanup")
        val confirmed = retry.indexOf("cleanup.copy(removed = true, reconstructed = false)")
        assertTrue(retry.indexOf("isRetryEligible(cleanup, present, signedIn)") in 0 until confirmed)
        assertTrue("deviceEmpty = accounts.isEmpty().takeIf { !it || cleanup.departureConfirmed }" in retry)
        assertTrue("retainPostWipeAccountState(" in wipe)
        assertTrue("wipeReport(outcome, mediaFailure, editorFailure, residueFailure)" in wipe)
        val activation = appState.substringAfter("inner class AccountSessionActivation").functionBody("prepare")
        val gate = activation.indexOf("if (!clearWipedDrafts(request.label,")
        val refuse = activation.indexOf("return null", startIndex = gate)
        assertTrue(gate >= 0 && refuse in gate until activation.indexOf("restoreSignedOutAccountForActivation("))
        val successor = wipe.indexOf("nextActiveAfterWipe(refreshedAccounts, wipedRef, inView)")
        assertTrue(successor in 0 until wipe.indexOf("activeAccountRef = next"))
        val delete = sources.getValue("share/PrivateShareFiles.kt").functionBody("delete")
        assertTrue("val id = shareId(uri) ?: return true" in delete && "resolve(" !in delete)
    }

    /**
     * Ordinary attachment transfers carry their account tag, wherever a request is built. `AccountResidueCleanupTest`
     * owns the inert replacement spec and `NotificationActionAccountWorkTest` the notification-action tags.
     */
    @Test
    fun attachmentTransfersCarryTheirAccountTag() {
        val attachments = sources.filterValues { "OneTimeWorkRequestBuilder<AttachmentDownloadWorker>" in it }
        assertEquals(setOf("state/AttachmentAccountResidue.kt", "state/AttachmentDownloadWorker.kt"), attachments.keys)
        attachments.filterKeys { it.endsWith("Worker.kt") }.values.forEach { source ->
            val builders = Regex("""OneTimeWorkRequestBuilder<AttachmentDownloadWorker>""").findAll(source).count()
            val tagged = Regex("""\.addTag\(attachmentAccountTag\(request\.accountRef\)\)""").findAll(source).count()
            assertTrue(builders > 0)
            assertEquals(builders, tagged)
        }
    }

    private fun assertEvidence(ledger: Map<String, Decision>) {
        ledger.forEach { (entry, decision) ->
            when (decision) {
                is Decision.Registry ->
                    assertTrue("$entry: ${decision.call}", residueSources.any { decision.call in it })
                is Decision.Own -> assertTrue("$entry: ${decision.call}", sources.values.any { decision.call in it })
                is Decision.Device -> assertTrue(entry, decision.reason.isNotBlank())
                is Decision.OwnFile -> {
                    assertFalse(entry, preferenceFiles[decision.file] in setOf(null, Decision.ByKey))
                    assertTrue(entry, openings.any { it.name == decision.file && entry in keyPrefixesIn(it.path) })
                }
                else -> Unit
            }
        }
    }

    private fun keyPrefixesIn(path: String): Set<String> {
        val text = sources.getValue(path)
        val declared = DECLARED_PREFIX.findAll(text).map { it.groupValues[1] }
        val templated = TEMPLATE_PREFIX.findAll(text).map { it.groupValues[1] }
        val referenced =
            PREFIX_REFERENCE.findAll(text).mapNotNull { match ->
                resolve(path, match.groupValues.drop(1).first(String::isNotEmpty))
            }
        return (declared + templated + referenced).filterTo(mutableSetOf()) { KEY_PREFIX.matches(it) }
    }

    private fun sessionPlaintextDirectories(): Set<String> {
        val path = "media/MediaCacheDirs.kt"
        // The camera and paste folders are listed by the helper the session wipe walks.
        val body =
            sources.getValue(path).functionBody("wipeSessionAttachmentPlaintext") +
                sources
                    .getValue("media/OutgoingMediaDirs.kt")
                    .substringAfter("fun originals(")
                    .substringBefore("fun deleteUnkeptOriginals(")
        return Regex("""MediaCacheDirs\.\w+""").findAll(body).mapNotNullTo(mutableSetOf()) { resolve(path, it.value) }
    }

    private class Opening(
        val path: String,
        val argument: String,
        val name: String?,
    )

    private class Opener(
        val call: Regex,
        val index: Int,
        val defaultIn: String? = null,
    )

    private class Constant(
        val path: String,
        val name: String,
        val value: String,
    )

    private val sources: Map<String, String> = mainSources
    private val appState = sources.getValue("state/AppState.kt")
    private val cleaner = sources.getValue("state/AccountResidueCleanup.kt")
    private val actionWork = sources.getValue("notifications/NotificationActionAccountWork.kt")
    private val residueSources =
        listOf("AccountResidueCleanup.kt", "AccountResidueStores.kt", "AttachmentAccountResidue.kt")
            .map { sources.getValue("state/$it") } + actionWork

    private val openings: List<Opening> by lazy {
        sources.flatMap { (path, text) ->
            OPENERS.flatMap { opener ->
                opener.call
                    .findAll(text)
                    .map { match ->
                        val args = arguments(text, match.range.last)
                        val given =
                            args.firstOrNull(FILE_NAME_ARGUMENT::containsMatchIn) ?: args.getOrNull(opener.index)
                        val owner = if (given == null) checkNotNull(opener.defaultIn) else path
                        val argument =
                            given ?: checkNotNull(DEFAULT_FILE_NAME.find(sources.getValue(owner))).groupValues[1]
                        Opening(path, argument.replace(NAMED_ARGUMENT, ""), resolve(owner, argument))
                    }.toList()
            }
        }
    }

    /** Resolves a string literal or a constant, preferring the named owner, then [path], then a unique value. */
    private fun resolve(
        path: String,
        expression: String,
        depth: Int = 0,
    ): String? {
        val text = expression.trim().replace(NAMED_ARGUMENT, "")
        val literal = LITERAL.matchEntire(text)?.groupValues?.get(1)
        if (literal != null || depth > MAX_ALIAS_DEPTH || !REFERENCE.matches(text)) return literal
        val owner = text.substringBeforeLast('.', "").substringAfterLast('.')
        val named = constants.filter { it.name == text.substringAfterLast('.') }
        val ownerDeclaration = Regex("""\b(object|class) $owner\b""")
        val owned = named.filter { owner.isNotEmpty() && ownerDeclaration.containsMatchIn(sources.getValue(it.path)) }
        val candidates = owned.ifEmpty { named.filter { it.path == path } }.ifEmpty { named }
        return candidates.mapNotNull { resolve(it.path, it.value, depth + 1) }.distinct().singleOrNull()
    }

    private val constants: List<Constant> by lazy {
        sources.flatMap { (path, text) ->
            CONSTANT.findAll(text).map { Constant(path, it.groupValues[1], it.groupValues[2]) }.toList()
        }
    }

    private companion object {
        const val ROOT = "src/main/java/dev/ipf/whitenoise/android"
        const val MAX_ALIAS_DEPTH = 4

        val mainSources: Map<String, String> by lazy {
            val root = appModuleFile(ROOT)
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
        }

        val OPENERS =
            listOf(
                Opener(Regex("""\bgetSharedPreferences\("""), 0),
                Opener(Regex("""(?<!class )\bKeystoreSecureStore\("""), 1),
                Opener(Regex("""(?<!class )\bKeystoreEditorStringStore\("""), 1),
                Opener(Regex("""(?<!class )\bPerAccountConsentPreferences\("""), 1),
                Opener(
                    Regex("""\bEncryptedAttachmentInstallerHandoffRecordStore\.create\("""),
                    1,
                    "state/AttachmentInstallerHandoffRecordStore.kt",
                ),
            )
        val DEFAULT_FILE_NAME = Regex("""fileName: String = (\w+)""")
        val CONSTANT = Regex("""\bconst val (\w+)\s*(?::\s*String)?\s*=\s*("[^"\n]*"|[A-Za-z_][\w.]*)""")
        val LITERAL = Regex(""""([^"$\\]*)"""")
        val REFERENCE = Regex("""[A-Za-z_][\w.]*""")
        val NAMED_ARGUMENT = Regex("""^\s*\w+\s*=(?!=)\s*""")
        val FILE_NAME_ARGUMENT = Regex("""^fileName\s*=(?!=)""")

        /** A file that receives a SharedPreferences from its owner instead of opening one. */
        val INJECTED = Regex("""\bSharedPreferences\b""")

        /** A file that takes a SharedPreferences parameter, nullable or not, whatever else it opens. */
        val PARAMETER = Regex("""\b\w+\s*:\s*SharedPreferences\??\s*[,)=]""")

        /** A key prefix: no spaces, ending with a separator, so an account or other value follows it. */
        val KEY_PREFIX = Regex("""[A-Za-z0-9_.:|-]*[A-Za-z0-9][A-Za-z0-9_.:|-]*[:._|-]""")
        val DECLARED_PREFIX = Regex("""\bconst val \w+\s*(?::\s*String)?\s*=\s*"([^"$\n]*)"""")
        val TEMPLATE_PREFIX = Regex(""""([A-Za-z0-9_.:|-]+)\$""")
        val PREFIX_REFERENCE = Regex("""\b([A-Za-z_][\w.]*)\s*\+|\$\{?([A-Za-z_][\w.]*)""")

        val DIRECTORY =
            Regex(
                """File\(\s*(?:[\w.]+\.)?(cacheDir|noBackupFilesDir|filesDir|dataDir)\s*,\s*([^,()]+?)\s*\)|""" +
                    """\b(cacheDir|noBackupFilesDir|filesDir|dataDir)\s*\.resolve\(\s*([^,()]+?)\s*\)""",
            )

        fun directoryBase(match: MatchResult) = match.groupValues[1].ifEmpty { match.groupValues[3] }

        fun directoryArgument(match: MatchResult) = match.groupValues[2].ifEmpty { match.groupValues[4] }

        /** The top-level arguments of the call whose `(` is at [open]. */
        fun arguments(
            text: String,
            open: Int,
        ): List<String> {
            val found = mutableListOf<String>()
            var depth = 0
            var start = open + 1
            var quote: Char? = null
            var index = open
            while (++index < text.length) {
                val char = text[index]
                when {
                    quote != null -> {
                        if (char == '\\') {
                            index++
                        } else if (char == quote) {
                            quote = null
                        }
                    }
                    char == '"' || char == '\'' -> quote = char
                    char in "([{" -> depth++
                    char in ")]}" && depth > 0 -> depth--
                    char in ")]}" || (char == ',' && depth == 0) -> {
                        found += text.substring(start, index).trim()
                        if (char != ',') return found.filter(String::isNotEmpty)
                        start = index + 1
                    }
                }
            }
            error("unterminated call at $open")
        }
    }
}
