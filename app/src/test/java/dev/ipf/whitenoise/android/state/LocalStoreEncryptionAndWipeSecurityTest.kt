package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePerson
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.ui.profile.clearSubmittedIdentityClipboard
import dev.ipf.whitenoise.android.ui.settings.PendingKeyExport
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfiguration
import dev.ipf.whitenoise.android.widget.ConversationWidgets
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.security.MessageDigest
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class LocalStoreEncryptionAndWipeSecurityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ConversationWidgetConfiguration.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")
            },
        )
    }

    @After
    fun tearDown() {
        ConversationWidgetConfiguration.installKeyProvider(null)
    }

    @Test
    fun contactDetailsAndPicturesAreEncryptedAtRest() {
        val legacyPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val securePrefs =
            context.getSharedPreferences(ContactDetailsSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()

        val root = File(tempFolder.root, "contact-pictures")
        val pictureStore = ContactPictureStore(ContactDetailsSecureStore.create(context, legacyPrefs), root)
        val pngBytes = contactPicturePng(Color.GREEN)
        val secretNickname = "Secret Contact Alias"
        val secretNote = "Private meeting note 42"

        assertTrue(
            pictureStore.save(
                account = ACCOUNT_A,
                contact = PUBKEY_A,
                nickname = secretNickname,
                notes = secretNote,
                change = ContactPictureChange.Replace(pngBytes),
            ) { true },
        )

        assertTrue(legacyPrefs.all.keys.none(ContactDetailsSecureStore::isPrivateContactRecordKey))
        assertEquals(setOf("payload"), securePrefs.all.keys)
        val rawSealed = securePrefs.getString("payload", "").orEmpty()
        assertFalse(rawSealed.contains(secretNickname))
        assertFalse(rawSealed.contains(secretNote))
        assertFalse(rawSealed.contains(PUBKEY_A))

        val ref = checkNotNull(pictureStore.reference(ACCOUNT_A, PUBKEY_A))
        assertTrue(ref.fileName.endsWith(".enc"))
        val encryptedFile = File(File(root, ref.owner), ref.fileName)
        val rawFileBytes = encryptedFile.readBytes()
        assertTrue(EncryptedFileEnvelope.hasEnvelopeHeader(rawFileBytes))
        val pngMagic = listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        assertFalse(rawFileBytes.take(4) == pngMagic)
        assertArrayEquals(pngBytes, pictureStore.read(ref))

        // Tampering with ciphertext fails closed.
        rawFileBytes[rawFileBytes.lastIndex] = (rawFileBytes.last().toInt() xor 0xFF).toByte()
        encryptedFile.writeBytes(rawFileBytes)
        assertNull(pictureStore.read(ref))
    }

    @Test
    fun legacyContactDetailsAndPlaintextPngMigrateOneWay() {
        val legacyPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val securePrefs =
            context.getSharedPreferences(ContactDetailsSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()

        val root = File(tempFolder.root, "contact-pictures-migrate")
        val pngBytes = contactPicturePng(Color.BLUE)
        val legacyFileName = "11111111-1111-1111-1111-111111111111.png"
        val nickKey = checkNotNull(ContactNicknamePreferences.preferenceKey(ACCOUNT_A, PUBKEY_B))
        val notesKey = checkNotNull(ContactNotesPreferences.preferenceKey(ACCOUNT_A, PUBKEY_B))
        val legacyOwner = sha256Hex(ACCOUNT_A)
        val legacyContactDigest = sha256Hex(PUBKEY_B)
        val legacyPicKey = "$CONTACT_PICTURE_PREFIX$legacyOwner:$legacyContactDigest"
        val legacyPngFile = File(File(root, legacyOwner), legacyFileName)
        legacyPngFile.parentFile!!.mkdirs()
        legacyPngFile.writeBytes(pngBytes)
        assertTrue(
            legacyPrefs
                .edit()
                .putString(nickKey, "Legacy Alias")
                .putString(notesKey, "Legacy Note")
                .putString(legacyPicKey, legacyFileName)
                .commit(),
        )

        val migratedStore = ContactPictureStore(ContactDetailsSecureStore.create(context, legacyPrefs), root)
        assertEquals("Legacy Alias", migratedStore.records.nickname(ACCOUNT_A, PUBKEY_B))
        assertEquals("Legacy Note", migratedStore.records.notes(ACCOUNT_A, PUBKEY_B))
        assertTrue(legacyPrefs.all.keys.none(ContactDetailsSecureStore::isPrivateContactRecordKey))

        val legacyRef = checkNotNull(migratedStore.reference(ACCOUNT_A, PUBKEY_B))
        assertArrayEquals(pngBytes, migratedStore.read(legacyRef))
        assertFalse("legacy plaintext PNG must be deleted after migration", legacyPngFile.exists())
        val migratedRef = checkNotNull(migratedStore.reference(ACCOUNT_A, PUBKEY_B))
        assertTrue(migratedRef.fileName.endsWith(".enc"))
        assertArrayEquals(pngBytes, migratedStore.read(migratedRef))
    }

    @Test
    fun chatFoldersAndNotificationProfilesEncryptAtRestAndMigrateLegacyPlaintext() {
        val legacyFolders =
            context.getSharedPreferences(ChatFolderSecureStore.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedFolders =
            context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyFolders.edit().clear().commit()
        sealedFolders.edit().clear().commit()
        val legacyFolderJson =
            """[{"id":"f1","name":"Secret Folder","description":"VIP","order":0,""" +
                """"showWhenEmpty":true,"sort":"RECENT"}]"""
        legacyFolders
            .edit()
            .putInt("cf:$ACCOUNT_A:v", 3)
            .putString("cf:$ACCOUNT_A:folders", legacyFolderJson)
            .putString("cf:$ACCOUNT_A:r:f1", """{"includeMemberPubkeys":["$PUBKEY_A"],"keyword":"classified"}""")
            .putStringSet("cf:$ACCOUNT_A:m:f1", setOf(GROUP_A))
            .commit()

        val folders = ChatFolderPreferences(context)
        assertEquals("Secret Folder", folders.foldersFor(ACCOUNT_A).single().name)
        assertEquals("classified", folders.folderRule(ACCOUNT_A, "f1")?.keyword)
        assertEquals(setOf(GROUP_A), folders.membershipFor(ACCOUNT_A, "f1"))
        assertTrue("legacy plaintext chat folder keys must be removed", legacyFolders.all.isEmpty())
        assertEquals(setOf("payload"), sealedFolders.all.keys)
        val rawFolderBlob = sealedFolders.getString("payload", "").orEmpty()
        assertFalse(rawFolderBlob.contains("Secret Folder"))
        assertFalse(rawFolderBlob.contains("classified"))
        assertFalse(rawFolderBlob.contains(PUBKEY_A))

        val legacyProfiles =
            context.getSharedPreferences(NotificationProfilePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedProfiles =
            context.getSharedPreferences(NotificationProfilePreferences.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyProfiles.edit().clear().commit()
        sealedProfiles.edit().clear().commit()
        val legacyProfileJson =
            """{"profiles":[{"id":"p1","name":"Executive VIP",""" +
                """"allowedChats":[{"accountRef":"$ACCOUNT_A","groupIdHex":"$GROUP_A"}],""" +
                """"allowedPeople":[{"accountRef":"$ACCOUNT_A","accountIdHex":"$PUBKEY_A"}]}]}"""
        legacyProfiles.edit().putString("state.v1", legacyProfileJson).commit()

        val profiles = NotificationProfilePreferences(context)
        val profileState = profiles.state.value
        val migratedProfile = profileState.profiles.single()
        assertEquals("Executive VIP", migratedProfile.name)
        assertTrue("legacy plaintext notification profile must be removed", legacyProfiles.all.isEmpty())
        assertEquals(setOf("payload"), sealedProfiles.all.keys)
        val rawProfilesBlob = sealedProfiles.getString("payload", "").orEmpty()
        assertFalse(rawProfilesBlob.contains("Executive VIP"))
        assertFalse(rawProfilesBlob.contains(PUBKEY_A))
        assertFalse(rawProfilesBlob.contains(GROUP_A))
    }

    @Test
    fun memberMutesAndHiddenMessagesEncryptAtRestAndMigrateLegacyPlaintext() {
        val legacyMutes = context.getSharedPreferences("whitenoise.member_mute", Context.MODE_PRIVATE)
        val sealedMutes =
            context.getSharedPreferences(MemberMutePreferences.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyMutes.edit().clear().commit()
        sealedMutes.edit().clear().commit()
        val legacyMuteEntry = checkNotNull(MemberMutePreferences.memberKeyOrNull(ACCOUNT_A, GROUP_A, PUBKEY_A))
        legacyMutes.edit().putStringSet("mutedMembers", setOf(legacyMuteEntry)).commit()

        val mutes = MemberMutePreferences(context)
        assertTrue(mutes.isMuted(ACCOUNT_A, GROUP_A, PUBKEY_A))
        assertTrue("legacy plaintext member mute keys must be removed", legacyMutes.all.isEmpty())
        assertEquals(setOf("payload"), sealedMutes.all.keys)
        val rawMutesBlob = sealedMutes.getString("payload", "").orEmpty()
        assertFalse(rawMutesBlob.contains(PUBKEY_A))
        assertFalse(rawMutesBlob.contains(GROUP_A))

        val legacyMain = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val sealedHidden =
            context.getSharedPreferences(MessageHideSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyMain.edit().clear().commit()
        sealedHidden.edit().clear().commit()
        val hideKey = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT_A, GROUP_A))
        legacyMain.edit().putStringSet(hideKey, setOf("deadbeef1234")).commit()

        val hideStore = MessageHideSecureStore.create(context, legacyMain)
        assertEquals(setOf("deadbeef1234"), MessageHidePreferences.readHiddenMessageIds(hideStore, ACCOUNT_A, GROUP_A))
        assertFalse("legacy plaintext hidden_messages key must be removed", legacyMain.contains(hideKey))
        assertEquals(setOf("payload"), sealedHidden.all.keys)
        val rawHiddenBlob = sealedHidden.getString("payload", "").orEmpty()
        assertFalse(rawHiddenBlob.contains("deadbeef1234"))
        assertFalse(rawHiddenBlob.contains(GROUP_A))
    }

    @Test
    fun voiceDraftsEncryptAtRestMigrateLegacyM4aAndCleanEphemeralPlaybackCopy() {
        val store = VoiceDraftStore(tempFolder.root)
        val key = VoiceNoteKey(ACCOUNT_A, GROUP_A)
        val fakeM4a = minimalCleanM4aBytes("secret-voice-payload".toByteArray(Charsets.UTF_8))
        val recording = File(store.recordingDirectory(key), "voice-1.m4a").apply { writeBytes(fakeM4a) }

        val draft = checkNotNull(store.commit(key, recording, 4_200L, null))
        assertFalse("recording plaintext file must be deleted on commit", recording.exists())
        assertTrue(draft.file.name.endsWith(".enc"))
        val rawDiskBytes = draft.file.readBytes()
        assertTrue(EncryptedFileEnvelope.hasEnvelopeHeader(rawDiskBytes))
        assertFalse(String(rawDiskBytes, Charsets.ISO_8859_1).contains("ftypM4A"))
        assertFalse(String(rawDiskBytes, Charsets.ISO_8859_1).contains("secret-voice-payload"))
        assertArrayEquals(fakeM4a, VoiceDraftStore.readAudioBytes(draft.file))

        val ephemeralDir = File(tempFolder.root, "ephemeral")
        val handle = checkNotNull(VoiceDraftCipher.materializeEphemeral(draft.file, ephemeralDir))
        assertTrue(handle.file.isFile)
        assertArrayEquals(fakeM4a, handle.file.readBytes())
        handle.close()
        assertFalse("ephemeral decrypted voice file must be deleted on close", handle.file.exists())

        val legacyKey = VoiceNoteKey(ACCOUNT_B, GROUP_A)
        val legacyDir = store.recordingDirectory(legacyKey)
        val legacyTake = File(legacyDir, "take-100.m4a").apply { writeBytes(fakeM4a) }
        File(legacyDir, "take.json").writeText(
            """{"v":1,"state":"review","file":"take-100.m4a","durationMs":1500,"stopReason":null}""",
        )
        val recovered = store.recover(legacyKey) as VoiceDraftRecovery.Ready
        val migratedFile = recovered.draft.file
        assertTrue(migratedFile.name.endsWith(".enc"))
        assertFalse("legacy plaintext take-*.m4a must be removed after migration", legacyTake.exists())
        assertArrayEquals(fakeM4a, VoiceDraftStore.readAudioBytes(migratedFile))
    }

    @Test
    fun wipeAndReconciliationClearDeviceLinkOffersProfilesMutesHiddenAndRemoteSignersWithoutUi() =
        runBlocking {
            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val offers = seedResidueStores(state)

            state.clearWipedAccountResidue(ACCOUNT_A, wipedShareAccount = PUBKEY_A, knownGroupIds = setOf(GROUP_A))

            assertNull(offers.stage(PUBKEY_A))
            assertFalse(offers.repair(PUBKEY_A).needsConfirmation)
            assertEquals(DeviceLinkOfferStage.Offer, offers.stage(PUBKEY_B))
            assertTrue(offers.repair(PUBKEY_B).needsConfirmation)

            val profilesAfterFirst = state.notificationProfiles.state.value
            val vipAfterFirst = profilesAfterFirst.profiles.single { it.id == "vip" }
            assertEquals(setOf(NotificationProfileChat(ACCOUNT_B, GROUP_A)), vipAfterFirst.allowedChats)
            assertEquals(setOf(NotificationProfilePerson(ACCOUNT_B, PUBKEY_B)), vipAfterFirst.allowedPeople)
            assertFalse(state.memberMutePreferences.isMuted(ACCOUNT_A, GROUP_A, PUBKEY_B))
            assertTrue(state.memberMutePreferences.isMuted(ACCOUNT_B, GROUP_A, PUBKEY_A))
            assertTrue(state.hiddenMessageIdsInGroup(ACCOUNT_A, GROUP_A).isEmpty())
            assertEquals(setOf("msg-b"), state.hiddenMessageIdsInGroup(ACCOUNT_B, GROUP_A))
            assertFalse(PUBKEY_A in state.rememberedRemoteSignerAccounts())
            assertTrue(PUBKEY_B in state.rememberedRemoteSignerAccounts())

            val emptyAbsent = AccountResidueMatch.absentFrom(emptyList<AccountSummaryFfi>())
            state.accountResidueStores().forEach { it.removeAccounts(emptyAbsent) }

            assertNull(offers.stage(PUBKEY_B))
            assertFalse(offers.repair(PUBKEY_B).needsConfirmation)
            assertTrue(
                context
                    .getSharedPreferences(DeviceLinkOffers.PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .all
                    .isEmpty(),
            )
            val profilesAfterEmpty = state.notificationProfiles.state.value
            val vipAfterEmpty = profilesAfterEmpty.profiles.single { it.id == "vip" }
            assertTrue(vipAfterEmpty.allowedChats.isEmpty())
            assertTrue(vipAfterEmpty.allowedPeople.isEmpty())
            val remainingMutes = state.memberMutePreferences.state.value
            assertTrue(remainingMutes.isEmpty())
            assertTrue(state.hiddenMessageIdsInGroup(ACCOUNT_B, GROUP_A).isEmpty())
            assertTrue(state.rememberedRemoteSignerAccounts().isEmpty())
        }

    @Test
    fun widgetErrorLogRedactsThrowableInReleaseBuilds() {
        ShadowLog.clear()
        val secretError = IllegalStateException("nsec1supersecretvalue")

        ConversationWidgets.logWidgetObserverError(secretError, isDebug = false)
        val releaseEntry = ShadowLog.getLogsForTag("ConversationWidgets").last()
        assertNull("release log must not attach raw throwable", releaseEntry.throwable)
        assertFalse(releaseEntry.msg.contains("nsec1supersecretvalue"))
        assertTrue(releaseEntry.msg.contains("IllegalStateException"))

        ShadowLog.clear()
        ConversationWidgets.logWidgetObserverError(secretError, isDebug = true)
        val debugEntry = ShadowLog.getLogsForTag("ConversationWidgets").last()
        assertNotNull("debug log preserves throwable for diagnostics", debugEntry.throwable)
    }

    @Test
    fun addIdentityClipboardClearNormalizesNostrPrefixAndUriClips() {
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val bareNsec = "nsec1" + "a".repeat(58)

        clipboard.setPrimaryClip(ClipData.newPlainText("key", "nostr:$bareNsec"))
        clearSubmittedIdentityClipboard(context, bareNsec)
        assertFalse(clipboard.hasPrimaryClip())

        clipboard.setPrimaryClip(ClipData.newRawUri("key", Uri.parse("nostr:$bareNsec")))
        clearSubmittedIdentityClipboard(context, bareNsec)
        assertFalse(clipboard.hasPrimaryClip())

        clipboard.setPrimaryClip(ClipData.newPlainText("other", "unrelated note"))
        clearSubmittedIdentityClipboard(context, bareNsec)
        assertTrue(clipboard.hasPrimaryClip())
        val remainingClip = checkNotNull(clipboard.primaryClip)
        assertEquals("unrelated note", remainingClip.getItemAt(0).text.toString())
    }

    @Test
    fun secretModelsRedactSensitiveFieldsInToString() {
        val export = PendingKeyExport(encrypted = false, content = "nsec1verysecretkey", createdAtMillis = 123L)
        assertFalse(export.toString().contains("nsec1verysecretkey"))
        assertTrue(export.toString().contains("<redacted>"))

        val answer = AgentQuestionAnswer(questionId = "q1", optionIds = listOf("o1"), text = "top-secret-token")
        assertFalse(answer.toString().contains("top-secret-token"))
        assertTrue(answer.toString().contains("<redacted>"))

        val secretRequest =
            AgentRequest.Questions(
                answers = listOf(answer),
                words = "my-secret-password",
                secret = true,
            )
        assertFalse(secretRequest.toString().contains("top-secret-token"))
        assertFalse(secretRequest.toString().contains("my-secret-password"))
        assertTrue(secretRequest.toString().contains("<redacted>"))
    }

    private suspend fun seedResidueStores(state: WhiteNoiseAppState): DeviceLinkOffers {
        val offers = DeviceLinkOffers.shared(context)
        offers.recordSignIn(PUBKEY_A, otherInstallationFound = true)
        offers.recordSignIn(PUBKEY_B, otherInstallationFound = true)
        context
            .getSharedPreferences(DeviceLinkOffers.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(DeviceLinkOffers.REPAIR_PREFIX + PUBKEY_A, true)
            .putBoolean(DeviceLinkOffers.REPAIR_PREFIX + PUBKEY_B, true)
            .commit()
        assertTrue(
            state.notificationProfiles.save(
                NotificationProfile(
                    id = "vip",
                    name = "VIP",
                    allowedChats =
                        setOf(
                            NotificationProfileChat(ACCOUNT_A, GROUP_A),
                            NotificationProfileChat(ACCOUNT_B, GROUP_A),
                        ),
                    allowMentions = false,
                    schedule = null,
                    createdAtMs = 1L,
                    allowedPeople =
                        setOf(
                            NotificationProfilePerson(ACCOUNT_A, PUBKEY_A),
                            NotificationProfilePerson(ACCOUNT_B, PUBKEY_B),
                        ),
                ),
            ),
        )
        state.memberMutePreferences.setMuted(ACCOUNT_A, GROUP_A, PUBKEY_B, muted = true)
        state.memberMutePreferences.setMuted(ACCOUNT_B, GROUP_A, PUBKEY_A, muted = true)
        assertTrue(state.hideMessageForMe(ACCOUNT_A, GROUP_A, "msg-a"))
        assertTrue(state.hideMessageForMe(ACCOUNT_B, GROUP_A, "msg-b"))
        state.rememberRemoteSignerAccount(PUBKEY_A, remote = true)
        state.rememberRemoteSignerAccount(PUBKEY_B, remote = true)
        return offers
    }

    private fun sha256Hex(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val ACCOUNT_A = "account-alpha"
        const val ACCOUNT_B = "account-beta"
        val PUBKEY_A = "aa".repeat(32)
        val PUBKEY_B = "bb".repeat(32)
        val GROUP_A = "cc".repeat(32)
    }
}
