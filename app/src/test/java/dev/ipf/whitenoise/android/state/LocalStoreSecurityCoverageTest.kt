package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRequestEncoder
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSourceFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for local store at-rest encryption, fail-closed Keystore reads, off-Main Keystore execution,
 * wipe residue reconciliation, release throwable logging, normalized identity clipboard cleanup, and
 * secret-bearing model `toString()` redaction (#5002, #5056).
 */
class LocalStoreSecurityCoverageTest {
    @Test
    fun localUserPreferenceStoresEncryptThroughKeystoreSecureStore() {
        val contactDetails =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ContactDetailsSecureStore.kt")
        assertTrue("KeystoreSecureStore(" in contactDetails)
        assertTrue("whitenoise.contact_details.keystore" in contactDetails)
        assertTrue("edit.commit()" in contactDetails)

        val chatFolders = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatFolderSecureStore.kt")
        assertTrue("KeystoreSecureStore(" in chatFolders)
        assertTrue("whitenoise.chat_folders.keystore" in chatFolders)
        assertTrue("edit.commit()" in chatFolders)

        val profiles =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationProfilePreferences.kt")
        assertTrue("KeystoreSecureStore(" in profiles)
        assertTrue("whitenoise.notification_profiles.keystore" in profiles)
        assertTrue("replaceAllDurably(" in profiles)

        val mutes = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MemberMutePreferences.kt")
        assertTrue("KeystoreSecureStore(" in mutes)
        assertTrue("whitenoise.member_mute.keystore" in mutes)
        assertTrue("replaceAllDurably(" in mutes)

        val hides = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MessageHidePreferences.kt")
        assertTrue("KeystoreSecureStore(" in hides)
        assertTrue("whitenoise.hidden_messages.keystore" in hides)
        assertTrue("replaceAllDurably(" in hides)
    }

    @Test
    fun owningPreferenceClassesDoNotWritePlaintextDirectlyAndFailClosedOnKeystoreErrors() {
        listOf(
            "src/main/java/dev/ipf/whitenoise/android/state/ChatFolderPreferences.kt",
            "src/main/java/dev/ipf/whitenoise/android/state/ContactNicknamePreferences.kt",
            "src/main/java/dev/ipf/whitenoise/android/state/ContactNotesPreferences.kt",
        ).forEach { path ->
            val src = appModuleSource(path)
            assertFalse("$path must not write directly via preferences.edit()", "preferences.edit()" in src)
        }

        val profiles =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationProfilePreferences.kt")
        assertFalse("preferences.edit().put" in profiles)
        assertFalse(".putString(STATE_KEY" in profiles)
        assertTrue("loadFailed = true" in profiles.functionBody("load"))
        assertTrue("ensureLoadedLocked()" in profiles.functionBody("mutate"))
        assertTrue("ensureLoadedLocked()" in profiles.functionBody("removeMatchingAccounts"))

        val hides = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MessageHidePreferences.kt")
        assertTrue("readHiddenIdsOrNull(" in hides.functionBody("hideMessage"))

        val mutes = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MemberMutePreferences.kt")
        val setMutedFn = mutes.functionBody("setMuted")
        assertFalse("preferences.edit()" in setMutedFn)
        assertTrue("ioExecutor.execute" in setMutedFn)
        assertTrue("suspend fun awaitReady()" in mutes)
        assertFalse("isMutedForNotificationGate" in mutes)

        val notifContent =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateNotificationContent.kt")
        val receiptEligibility =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/NotificationUpdateReadScope.kt")
                .functionBody("readReceiptEligibility")
        val awaitReadyIdx = receiptEligibility.indexOf("memberMutePreferences.awaitReady()")
        val joinIdx = receiptEligibility.indexOf("mutesReady.await()")
        assertTrue("receipt eligibility must join member-mute readiness", awaitReadyIdx in 0 until joinIdx)
        assertTrue(joinIdx < receiptEligibility.indexOf("NotificationEligibility("))
        val processUpdate = notifContent.functionBody("processNotificationUpdate")
        val readEligibilityIdx = processUpdate.indexOf("readReceiptEligibility(update)")
        val shouldPostIdx = processUpdate.indexOf("shouldPostNotification(")
        assertTrue(
            "processNotificationUpdate must read member-mute eligibility before checking post policy",
            readEligibilityIdx in 0 until shouldPostIdx,
        )

        val pictures = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ContactPictureStore.kt")
        assertTrue("readAllOrNullLocked()" in pictures.functionBody("unreferencedLocked"))
        assertTrue("readAllOrNullLocked()" in pictures.functionBody("cleanOrphans"))

        val folderPrefs = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatFolderPreferences.kt")
        assertTrue("readSnapshotOffLock()" in folderPrefs.functionBody("readAccountFromDisk"))
        assertTrue("filterSurvivingWarmPlans(" in folderPrefs.functionBody("commitWarmPlans"))
        val folderResidue = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatFolderResidue.kt")
        assertTrue("recordActiveAccountWipeLocked(" in folderResidue.functionBody("removeMatchingAccounts"))
        assertTrue("synchronized(diskWriteLock)" in folderResidue.functionBody("removeMatchingAccounts"))
        assertTrue("synchronized(diskWriteLock)" in folderResidue.functionBody("enqueueFencedWriteLocked"))
    }

    @Test
    fun legacyMigrationAlwaysCommitsDurablyBeforeDeletingPlaintextKeys() {
        val durableCalls = listOf("putAllDurably(", "replaceAllDurably(", "writeAllDurably(")
        listOf(
            "src/main/java/dev/ipf/whitenoise/android/state/ContactDetailsSecureStore.kt" to "migrateLegacyLocked",
            "src/main/java/dev/ipf/whitenoise/android/state/ChatFolderSecureStore.kt" to
                "commitSnapshotMigrationLocked",
            "src/main/java/dev/ipf/whitenoise/android/state/ChatFolderSecureStore.kt" to "migrateLegacyLocked",
            "src/main/java/dev/ipf/whitenoise/android/state/MessageHidePreferences.kt" to "migrateLegacyLocked",
            "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationProfilePreferences.kt" to "load",
        ).forEach { (path, fnName) ->
            val body = appModuleSource(path).functionBody(fnName)
            assertTrue("$path:$fnName must commit durably before deleting legacy keys", durableCalls.any { it in body })
            assertFalse("$path:$fnName must not use deferred writeAll() for migration", "secureStore.writeAll(" in body)
        }
    }

    @Test
    fun voiceDraftStoreConstructionIsRestrictedToSanctionedOwners() {
        val root = mainSourceFile()
        val constructors =
            mainKotlinFiles()
                .filter { "VoiceDraftStore(" in it.readText() }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .toSortedSet()
        assertTrue(
            "unexpected VoiceDraftStore constructor sites: $constructors",
            constructors ==
                sortedSetOf(
                    "audio/VoiceDraftStore.kt",
                    "state/AccountWipePrivateCleanup.kt",
                    "state/VoiceDraftEvictionCleanup.kt",
                ),
        )
    }

    @Test
    fun contactPicturesAndFinalizedVoiceDraftsEncryptAtRestOffMain() {
        val pictures = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ContactPictureStore.kt")
        assertTrue("EncryptedFileEnvelope.writeEncryptedFile(" in pictures)
        assertTrue("EncryptedFileEnvelope.readEncryptedFile(" in pictures)
        assertTrue("migrateLegacyPlaintextPicture(" in pictures)

        val voiceDrafts = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/VoiceDraftStore.kt")
        assertTrue("VoiceDraftCipher.encryptToFile(" in voiceDrafts)
        assertTrue("migrateLegacyPlaintextDraft(" in voiceDrafts)
        assertTrue("migrateLegacyDrafts(" in voiceDrafts)
        assertTrue("chatLockFor(" in voiceDrafts)
        assertFalse("rootLocks" in voiceDrafts)

        val owner = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/VoiceNoteSessionOwner.kt")
        val completeFn = owner.functionBody("complete")
        assertTrue("withContext(io)" in completeFn)
        assertTrue("store.commit(" in completeFn)
        val ackFn = owner.functionBody("acknowledgeStop")
        assertTrue("withContext(io)" in ackFn)
        assertTrue("store.withStopReason(" in ackFn)

        val sender =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaSender.kt")
        val sendVoice = sender.functionBody("sendVoiceAttachment")
        assertTrue("VoiceDraftStore.readAudioBytes(file)" in sendVoice)
        assertFalse("file.readBytes()" in sendVoice)

        val player = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/RawVoicePlaybackPlayer.kt")
        assertTrue("VoiceDraftCipher.materializeEphemeral(" in player)
        assertTrue("source.close()" in player)
    }

    @Test
    fun wipeResidueReconciliationCoversDeviceLinksProfilesMutesHiddenMessagesAndRemoteSigners() {
        val stores = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AccountResidueStores.kt")
        assertTrue("voiceNotes.migrateLegacyDrafts()" in stores.functionBody("warmEncryptedLocalStores"))
        val fnStart = stores.indexOf("fun WhiteNoiseAppState.accountResidueStores()")
        assertTrue("missing accountResidueStores()", fnStart >= 0)
        val listStart = stores.indexOf("listOf(", fnStart)
        assertTrue("missing listOf in accountResidueStores()", listStart >= 0)
        val registry =
            stores.kotlinBlockFrom(
                openDelimiter = listStart + "listOf".length,
                description = "accountResidueStores listOf",
                opening = '(',
                closing = ')',
            )
        listOf(
            "DeviceLinkOffers.shared(appContext).removeAccounts(",
            "notificationProfiles.removeAccounts(",
            "memberMutePreferences.removeAccounts(",
            "removeHiddenMessagesForAccounts(",
            "removeRemoteSignerAccounts(",
        ).forEach { expected ->
            assertTrue("missing from accountResidueStores: $expected", expected in registry)
        }

        val wipe =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
                .functionBody("finishRevokedAccountWipe")
        assertTrue("?: wipedShareAccount" in wipe)
        assertTrue("forgetDeviceLinkState(wipedRef, wipedAccountId)" in wipe)

        val externalSigners =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateExternalSigners.kt")
        val rememberFn = externalSigners.functionBody("rememberRemoteSignerAccount")
        assertTrue("editor.commit()" in rememberFn)
        assertFalse(".apply()" in rememberFn)
    }

    @Test
    fun releaseLoggingClipboardNormalizationAndSecretToStringRedactionStayEnforced() {
        val widgets = appModuleSource("src/main/java/dev/ipf/whitenoise/android/widget/ConversationWidgets.kt")
        val logFn = widgets.functionBody("logWidgetObserverError")
        assertTrue("BuildConfig.DEBUG" in widgets)
        assertTrue("if (isDebug)" in logFn)
        assertTrue("error.javaClass.simpleName" in logFn)

        val addSheet = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/profile/AddIdentitySheet.kt")
        val clearFn = addSheet.functionBody("clearSubmittedIdentityClipboard")
        assertTrue("plainText(context)" in clearFn)
        assertTrue("IdentityEntryInput::pasteValue" in clearFn)

        val keyExport = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/KeyExportWrite.kt")
        assertTrue("override fun toString(): String" in keyExport && "<redacted>" in keyExport)

        val agentItem = appModuleSource("src/main/java/dev/ipf/whitenoise/android/core/agent/AgentItem.kt")
        assertTrue("override fun toString(): String" in agentItem && "<redacted>" in agentItem)

        val agentRequest = appModuleSource("src/main/java/dev/ipf/whitenoise/android/core/agent/AgentRequest.kt")
        assertTrue("override fun toString(): String" in agentRequest && "<redacted>" in agentRequest)
        val eventStart = agentRequest.indexOf("data class AgentRequestEvent(")
        assertTrue("missing AgentRequestEvent declaration", eventStart >= 0)
        val eventBlock =
            agentRequest.kotlinBlockFrom(
                openDelimiter = eventStart,
                description = "AgentRequestEvent body",
                searchForOpening = true,
            )
        assertTrue("AgentRequestEvent must override toString()", "override fun toString(): String" in eventBlock)
        assertTrue("AgentRequestEvent.toString() must redact content/tags", "<redacted>" in eventBlock)
    }

    /** Encoded secret agent question events keep wire serialization intact while redacting toString(). */
    @Test
    fun encodedAgentSecretQuestionRedactsToStringWhilePreservingWireSerialization() {
        val secretText = "sk-live-synthetic-secret-98765"
        val secretOption = "secret-option-42"
        val words = "Answered secretly"
        val agentKey = "aa".repeat(32)
        val rowId = "bb".repeat(32)
        val request =
            AgentRequest.Questions(
                answers = listOf(AgentQuestionAnswer("q-secret", listOf(secretOption), secretText)),
                words = words,
                secret = true,
            )
        val encoded = AgentRequestEncoder.encode(agentKey, rowId, request)

        val requestString = request.toString()
        val encodedString = encoded.toString()
        assertFalse(secretText in requestString)
        assertFalse(secretOption in requestString)
        assertFalse(words in requestString)
        assertTrue("<redacted>" in requestString)

        assertFalse(secretText in encodedString)
        assertFalse(secretOption in encodedString)
        assertFalse(words in encodedString)
        assertTrue("<redacted>" in encodedString)

        assertEquals(1202uL, encoded.kind)
        assertEquals(words, encoded.content)
        assertEquals(listOf("p", agentKey), encoded.tags[0])
        assertEquals(listOf("e", rowId), encoded.tags.last())
        val details = JSONObject(encoded.tags.single { it[0] == "details" }[1])
        assertEquals("questions", details.getString("action"))
        val encodedAnswer = details.getJSONArray("questions").getJSONObject(0)
        assertEquals("q-secret", encodedAnswer.getString("question"))
        assertEquals(secretOption, encodedAnswer.getJSONArray("options").getString(0))
        assertEquals(secretText, encodedAnswer.getString("text"))
    }
}
