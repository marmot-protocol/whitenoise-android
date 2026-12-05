package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.MediaCacheDirs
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
    private sealed interface Decision {
        /**
         * Cleared through `accountResidueStores()` or the wipe-only steps of
         * the residue cleaner, which call [call].
         */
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
    private val preferenceFiles: Map<String, Decision> =
        mapOf(
            "amber_signer_prefs" to Decision.Device("signer package name"),
            "conversation_widget_choices" to
                Decision.Registry("ConversationWidgetConfiguration(appContext).removeAccounts("),
            "conversation_widget_choices.keystore" to
                Decision.Registry("ConversationWidgetConfiguration(appContext).removeAccounts("),
            "darkmatter_app_updates" to Decision.Device("update check state"),
            "device_link_request_history" to Decision.Own("deviceLinkRequests.forgetAccount(account)"),
            "missed_device_links" to Decision.Own("deviceLinkRequests.forgetAccount(account)"),
            "notification_tap_tokens" to Decision.Registry("NotificationTapTokens.create(appContext).removeAccounts("),
            "pinned_conversation_token_verifiers" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "pinned_conversation_tokens" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "pinned_conversation_tokens.keystore" to Decision.Own("revokeTarget(accountRef, groupIdHex)"),
            "review_demo_receipt_secure_v1" to
                Decision.Device("one Developer Tools demo checkpoint, checked against the accounts"),
            "shared_plaintext_wipe" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "sign_in_alerts" to Decision.Own("signInAlerts.wipe("),
            "translation_choices" to Decision.Registry("lengthPrefixedAccountStore(TRANSLATION_PREFERENCES_NAME"),
            "tts_timing_preferences" to Decision.Device("speech timing setting"),
            "whitenoise" to Decision.ByKey,
            "whitenoise.app_lock.keystore" to Decision.Device("app lock setting"),
            "whitenoise.attachment_installer_handoff.keystore" to Decision.Registry("consumeInstallerHandoff"),
            "whitenoise.attachment_network_waits.keystore" to
                Decision.Registry("AutomaticAttachmentNetworkWaits.get(appContext).forgetAccounts("),
            "whitenoise.chat_folders" to Decision.Own("chatFolderPreferences.clearAllForAccount("),
            "whitenoise.chat_mute" to Decision.Own("chatMutePreferences.removeAccount(wipedRef)"),
            "whitenoise.composer_dictation" to Decision.Device("dictation setting"),
            "whitenoise.conversation_alerts" to Decision.Own("conversationAlertPreferences.clearAccount("),
            "whitenoise.conversation_channel_owners" to Decision.Own("deleteAccountNotificationChannels("),
            "whitenoise.conversation_notification_routing" to
                Decision.Registry("conversationNotificationRouting.forgetShortcuts("),
            "whitenoise.conversation_vibration" to
                Decision.Registry("conversationVibrationPreferences.removeAccounts("),
            "whitenoise.device_link_offers" to Decision.Own("offers.retainAccounts(accountIds)"),
            "whitenoise.drafts.keystore" to Decision.Own("draftWriter.removeAccount(wipedRef)"),
            "whitenoise.linked_device_notices" to
                Decision.Own("LinkedDeviceNotices.shared(appContext).forgetAccount(account)"),
            "whitenoise.member_mute" to Decision.Own("memberMutePreferences.clearAccount("),
            "whitenoise.notification_action_retries" to
                Decision.Registry("NotificationActionRetryStore.create(appContext).removeAccounts("),
            "whitenoise.notification_profile_repeats" to Decision.Own("notificationProfileRepeats.retainAccounts("),
            "whitenoise.notification_profiles" to Decision.Own("notificationProfiles.retainAccounts("),
            "whitenoise.notification_replies" to
                Decision.Registry("NotificationReplyCompletionStore.create(appContext).removeAccounts("),
            "whitenoise.photo_editor_sessions" to Decision.Own("editorSessionStore.removeAccount(wipedRef)"),
            "whitenoise.photo_editor_source_records" to Decision.Own("editorSourceStore::reconcile"),
            "whitenoise.profile_notification_overrides" to Decision.Own("profileNotificationOverrides.clearAccount("),
            "whitenoise.public_jpeg_previews" to Decision.Own("publicJpegPreviewPreferences.removeAccount(id)"),
            "whitenoise.push.safety" to Decision.Device("import and quarantine flags of the legacy push stores"),
            "whitenoise.push.tokens.keystore" to Decision.Own("pushTokenStore.clearPendingDisable(wipedRef)"),
            "whitenoise.tts_auto_read" to Decision.Registry("ttsAutoReadPreferences.removeAccounts("),
            "whitenoise.tts_engine" to Decision.Device("speech engine setting"),
            "whitenoise.tts_media_mix" to Decision.Device("speech mixing setting"),
            "whitenoise.tts_rate" to Decision.Device("speech rate setting"),
            "whitenoise.tts_voice" to Decision.Device("speech voice setting"),
            "whitenoise.tts_warning" to Decision.Device("speech warning acknowledgement"),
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
            "state/AttachmentInstallerHandoffRecordStore.kt|fileName" to
                "callers' constant names or the declared default",
            "state/KeystoreSecureStore.kt|fileName" to "the encrypted store's backing file, named by each caller",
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
            "attachment_download_" to Decision.Device("WorkManager unique name, not a preference key"),
            "attachment_download_account_" to Decision.Registry("attachmentAccountTag(accountRef)"),
            "attachment_download_auto_account_" to Decision.Registry("attachmentAutomaticAccountTag(accountRef)"),
            "attachment_download_identity_" to Decision.Registry("ATTACHMENT_IDENTITY_TAG_PREFIX"),
            "bubble_color_chat:" to Decision.MainKey,
            "bubble_color_global:" to Decision.MainKey,
            "cf:" to Decision.OwnFile("whitenoise.chat_folders"),
            "collapse_long_messages:" to Decision.MainKey,
            "committed_message_id_" to Decision.OwnFile("whitenoise.notification_replies"),
            "completed_" to Decision.OwnFile("whitenoise.notification_replies"),
            "contact_nickname:" to Decision.Own("clearContactPrivateDetails("),
            "contact_notes:" to Decision.Own("clearContactPrivateDetails("),
            "contact_picture:" to Decision.Own("clearContactPrivateDetails("),
            "conversation-" to Decision.Device("conversation shortcut id prefix, not a preference key"),
            "default_disappearing_messages:" to
                Decision.Own("defaultDisappearingMessagesPreferences.removeAccount(wipedRef)"),
            "failure_count_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "group." to Decision.OwnFile("pinned_conversation_tokens"),
            "hidden_messages:" to Decision.Own("clearHiddenMessagesForAccount(wipedRef)"),
            "lock_started_at_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "marmot-avatar:" to Decision.Device("in-memory image cache key"),
            "media_auto_download_matrix:" to Decision.MainKey,
            "notification_action_account_" to Decision.Registry("cancelAccountNotificationActions("),
            // The account digest each action record and tap token carries, removed with its record.
            "owner_" to Decision.Registry("NotificationActionRetryStore.create(appContext).removeAccounts("),
            "post_link." to Decision.OwnFile("whitenoise.linked_device_notices"),
            "private_key_reminder." to Decision.Own("privateKeyReminders.forget(id)"),
            "profile_messages_v1:" to Decision.Device("notification channel id prefix, not a preference key"),
            "ready_until." to Decision.OwnFile("whitenoise.linked_device_notices"),
            "recovery_message_id_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_scope_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_sequence_" to Decision.OwnFile("whitenoise.notification_replies"),
            "recovery_timeline_at_" to Decision.OwnFile("whitenoise.notification_replies"),
            "repair.rotation." to Decision.Own("offers.retainAccounts(accountIds)"),
            "review-demo:" to Decision.Device("Developer Tools demo run token"),
            "stage." to Decision.OwnFile("whitenoise.device_link_offers"),
            "started_" to Decision.OwnFile("whitenoise.notification_replies"),
            "tap_" to Decision.OwnFile("notification_tap_tokens"),
            "tap_time_" to Decision.OwnFile("notification_tap_tokens"),
            "touched_at_" to Decision.OwnFile("whitenoise.notification_action_retries"),
            "voice." to Decision.OwnFile("whitenoise.tts_voice"),
        )

    /** `base/name` of an app-private file or directory -> decision. */
    private val directories: Map<String, Decision> =
        mapOf(
            "cacheDir/audit_logs" to Decision.Registry("clearPreparedAuditLogShares("),
            "cacheDir/camera" to Decision.SessionPlaintext,
            "cacheDir/composer_paste" to Decision.SessionPlaintext,
            "cacheDir/composer_paste/native_drafts" to Decision.SessionPlaintext,
            "cacheDir/decrypted-media" to Decision.Own("clearMediaDiskCaches("),
            "cacheDir/display-avatars-v1" to Decision.Own("displayAvatars.clearAccount(wipedAccountRef)"),
            "cacheDir/display-thumbnails-v1" to Decision.Own("clearMediaDiskCaches("),
            "cacheDir/document_reader" to Decision.SessionPlaintext,
            "cacheDir/media-decoder-input" to Decision.Device("decoder input deleted after each decode"),
            "cacheDir/nostr_video" to Decision.SessionPlaintext,
            "cacheDir/notification_emoji" to Decision.Device("copies of the device's custom emoji"),
            "cacheDir/shared_media" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "cacheDir/startup_diagnostics" to Decision.Device("build, stage timings and native startup counts"),
            "cacheDir/transcripts" to Decision.Own("wipeSharedPlaintext(appContext, wipedAccountRef"),
            "cacheDir/upload_sources" to Decision.SessionPlaintext,
            "cacheDir/video_attachments" to Decision.SessionPlaintext,
            "cacheDir/voice_attachments" to Decision.SessionPlaintext,
            "dataDir/shared_prefs" to Decision.Device("legacy preference files read once for import"),
            "filesDir/Marmot" to Decision.Device("native runtime root; the native account wipe removes the account"),
            "filesDir/diagnostics" to Decision.Device("closed performance labels and clamped numbers"),
            "filesDir/emoji" to Decision.Device("the device's custom emoji images"),
            "filesDir/media-containment-canary" to Decision.Device("debug sandbox canary file"),
            "filesDir/startup_diagnostics" to Decision.Device("build, stage timings and native startup counts"),
            "noBackupFilesDir/account-wipe-cleanup" to
                Decision.Own("voice && shares && journal.finish(cleanup.account)"),
            "noBackupFilesDir/contact-pictures" to Decision.Own("clearContactPrivateDetails("),
            "noBackupFilesDir/dictation-diagnostics" to Decision.Device("dictation events and uptimes"),
            "noBackupFilesDir/display_avatars_dek_v1.bin" to Decision.Device("wrapping key of the avatar cache"),
            "noBackupFilesDir/dm-create-diagnostics" to Decision.Device("random interaction id and phases"),
            "noBackupFilesDir/inbound-share-files" to Decision.Own("shareFiles.leases.releaseAccount(account)"),
            "noBackupFilesDir/local-group-delete-cleanup" to Decision.Registry("localGroupDeleteCleanupJournal.run {"),
            "noBackupFilesDir/pending-forward-requests" to
                Decision.Own("forwardRequestPersistence.removeForAccount(wipedAccountRef)"),
            "noBackupFilesDir/pending-share-requests" to Decision.Device("one inbound share awaiting a destination"),
            "noBackupFilesDir/photo-editor-sources" to Decision.Own("editorSourceStore::reconcile"),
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
            MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES.keys + AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX,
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

    @Test
    fun signOutAndWipeRunTheCleanerAfterChannelCleanup() {
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val wipeCleanup = wipe.indexOf("clearWipedAccountResidue(wipedRef, wipedShareAccount, knownGroupIds)")
        assertTrue(wipeCleanup >= 0)
        // Channel cleanup reads vibration selections and the delete journal to find the account's channels and
        // shortcuts, so it must run first.
        assertTrue(wipe.indexOf("clearRevokedConversationShortcutsForAccount(") in 0 until wipeCleanup)
        assertFalse("purgeWipedAccountSources(" in wipe)

        val signOut = appState.functionBody("finishOwnedSignOutLocked")
        assertTrue("clearSignedOutAccountResidue(account)" in signOut)
        assertFalse("wipeSignedOutMedia(" in signOut)

        val refresh = appState.functionBody("refreshAccountSnapshot")
        assertTrue("scheduleAccountResidueReconciliation(refreshedAccounts, requestToken)" in refresh)
        assertFalse("scheduleDisplayAvatarAccountReconciliation(" in refresh)

        val wiped = cleaner.functionBody("clearWipedAccountResidue")
        val steps =
            listOf(
                "purgeWipedAccountSources(",
                "cancelAccountAttachmentWork(",
                "cancelAccountNotificationActions(",
                "accountResidueStores()",
                "clearPreparedAuditLogShares(",
                "pruneWork()",
            )
        steps.forEach { assertTrue(it, it in wiped) }
        // Finished rows keep plaintext input until pruned, so pruning follows every cancellation.
        assertEquals(steps.map(wiped::indexOf).sorted(), steps.map(wiped::indexOf))
        val signedOut = cleaner.functionBody("clearSignedOutAccountResidue")
        listOf("cancelNotificationActionsFor(", "wipeSignedOutMedia(").forEach { assertTrue(it, it in signedOut) }
        assertFalse("pruneWork()" in signedOut)
        val retained = cleaner.functionBody("scheduleAccountResidueReconciliation")
        listOf(
            "scheduleDisplayAvatarAccountReconciliation(",
            "accountListLifetime.runIfCurrent(",
            "AccountResidueMatch.absentFrom(accounts)",
            "store.removeAccounts(absent)",
            "conversationNotificationRouting.forgetAll()",
        ).forEach { assertTrue(it, it in retained) }
    }

    /**
     * The wiped account's voice takes and inbound-share leases are deleted with checked results that reach the wipe
     * receipt. The obligation is recorded before native removal and retried for accounts an accepted list lacks.
     */
    @Test
    fun wipePrivateDraftCleanupResultsReachTheReceipt() {
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val prepare = wipe.indexOf("prepareAccountWipeCleanup(wipedRef, wipedShareAccount, retireSession)")
        assertTrue(prepare in 0 until wipe.indexOf("wipeAccountAndPurgeVoiceDrafts(wipedRef)"))
        assertTrue("discardRejectedAccountWipeCleanup(wipedRef, retireSession)" in wipe)
        assertTrue("wipeDecryptedMediaFromDisk(wipedRef, retireSession, wipedShareAccount)" in wipe)

        val media = sources.getValue("state/AppStateMediaWipe.kt").functionBody("wipeDecryptedMediaFromDisk")
        assertTrue("AccountWipeCleanup(wipedAccountRef, wipedShareAccount, removed = true)" in media)
        val finish = media.indexOf("finishAccountWipeCleanup(cleanup, shareFiles())")
        assertTrue(finish >= 0 && media.indexOf("failed = true", finish) > finish)

        val cleanup = sources.getValue("state/AccountWipePrivateCleanup.kt")
        val drafts = cleanup.functionBody("finishAccountWipeCleanup")
        assertTrue(drafts.indexOf("journal.pendingFor(cleanup.account)") in 0 until drafts.indexOf("purgeAccount("))
        listOf(
            "purgeAccount(cleanup.account)",
            "leases.releaseAccount(account)",
            "voice && shares && journal.finish(",
        ).forEach { assertTrue(it, it in drafts) }
        val prepareBody = cleanup.functionBody("prepareAccountWipeCleanup")
        assertTrue("journal.record(AccountWipeCleanup(accountRef, shareAccount, removed = owed))" in prepareBody)
        assertTrue("if (recorded) unrecordedAccountWipeRemovals -= accountRef" in prepareBody)
        val discard = cleanup.functionBody("discardRejectedAccountWipeCleanup")
        assertTrue("journal.owesConfirmedCleanup(accountRef) || journal.finish(accountRef)" in discard)
        val retention = cleaner.functionBody("scheduleAccountResidueReconciliation")
        assertTrue("retryAccountWipeCleanup(accounts, accountListToken)" in retention)
        // A label signed in again before the retry runs finishes its cleanup before any session for it opens.
        val activation = appState.substringAfter("inner class AccountSessionActivation").functionBody("prepare")
        val gate = activation.indexOf("if (!clearWipedDrafts(request.label) || ")
        assertTrue(gate in 0 until activation.indexOf("restoreSignedOutAccountForActivation("))
        // Only a confirmed removal is finished there, so a failed wipe keeps the drafts of an account it never removed.
        // An unreadable record may hold a confirmed removal, so activation finishes it as removed.
        val activationGate = cleanup.functionBody("clearWipedDrafts")
        assertTrue("if (!unreadable && pending?.removed != true) return true" in activationGate)
        assertTrue("readAccountWipeCleanup {" in activationGate && "hasRecord(account)" in activationGate)
        assertTrue("?: return@withLock !journal.hasRecord(cleanup.account)" in drafts)
        assertTrue("cleanup.takeIf { it.removed && journal.hasRecord(cleanup.account) }" in drafts)
        assertTrue("recorded?.removed != true && !journal.record(pending.copy(removed = true))" in drafts)
        assertTrue("unrecordedAccountWipeRemovals += cleanup.account" in drafts)
        assertTrue("account in unrecordedAccountWipeRemovals" in activationGate)
        // A damaged record lost its share identity, so activation derives it from the label when the list lacks it.
        assertTrue("shareAccountOf(account)?.let { AccountWipeCleanup(account, it, removed = true) }" in activationGate)
        assertTrue("?: runCatchingCancellable { resolveAccountIdHex(account) }.getOrNull()" in cleanup)
        // A current list without the account confirms its removal before either delete runs, checked under the lock.
        assertTrue("finishAccountWipeCleanup(cleanup.copy(removed = true), shareFiles, current)" in cleanup)
        assertTrue(drafts.indexOf("if (!stillCurrent()) return@withLock false") in 0 until drafts.indexOf("journal"))

        val voice = sources.getValue("audio/VoiceDraftStore.kt").functionBody("purgeAccount")
        assertTrue("dir.deleteRecursively() && Files.notExists(" in voice)
        val leases = sources.getValue("share/PrivateShareLeases.kt").functionBody("releaseAccount")
        assertTrue("fun releaseAccount(account: String): Boolean" in sources.getValue("share/PrivateShareLeases.kt"))
        assertTrue("!delete(Uri.parse(uri))" in leases && "deleteFile(file)" in leases)
        assertFalse("file.delete()" in leases)
        assertTrue("root.listFiles() ?: return@synchronized false" in leases)
        assertTrue("if (leases.containsValue(null)) return@synchronized false" in leases)
        val files = sources.getValue("share/PrivateShareFiles.kt")
        val delete = files.functionBody("delete")
        assertTrue("val id = shareId(uri) ?: return true" in delete && "resolve(" !in delete)
    }

    @Test
    fun queuedWorkCarriesItsAccountTag() {
        val encoders = sources.filterValues { "NotificationActionWorkData.encode(" in it }
        assertEquals(3, encoders.size)
        encoders.forEach { (path, source) ->
            val builders = Regex("""OneTimeWorkRequestBuilder<""").findAll(source).count()
            val tagged =
                Regex("""\.addTag\(notificationActionAccountTag\(action\.target\.accountRef\)\)""")
                    .findAll(source)
                    .count()
            assertEquals(path, builders, tagged)
        }
        val cancel = actionWork.functionBody("cancelAccountNotificationActions")
        listOf("cancelAllWorkByTag(tag)", "getWorkInfosByTag(tag)").forEach { assertTrue(it, it in cancel) }

        val attachments = sources.filterValues { "OneTimeWorkRequestBuilder<AttachmentDownloadWorker>" in it }
        assertEquals(setOf("state/AttachmentAccountResidue.kt", "state/AttachmentDownloadWorker.kt"), attachments.keys)
        // The inert spec that replaces an account's unfinished transfers before cancelling keeps that work's tags.
        assertTrue("info.tags.forEach(::addTag)" in attachments.getValue("state/AttachmentAccountResidue.kt"))
        attachments.filterKeys { it.endsWith("Worker.kt") }.values.forEach { source ->
            val builders = Regex("""OneTimeWorkRequestBuilder<AttachmentDownloadWorker>""").findAll(source).count()
            val tagged = Regex("""\.addTag\(attachmentAccountTag\(request\.accountRef\)\)""").findAll(source).count()
            assertEquals(builders, tagged)
        }
    }

    @Test
    fun sessionPlaintextWipeIncludesCameraCaptures() {
        assertTrue(MediaCacheDirs.CAMERA in sessionPlaintextDirectories())
        val mediaIo = sources.getValue("ui/conversation/media/MediaIo.kt")
        assertFalse("\"camera\"" in mediaIo)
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
        val body = sources.getValue(path).functionBody("wipeSessionAttachmentPlaintext")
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
