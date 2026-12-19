package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftCipher
import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.VoiceNoteSessionOwner
import dev.ipf.whitenoise.android.audio.VoiceRecorderHooks
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingStopReason
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Verifies fail-closed Keystore reads, wipe resilience when Keystore throws, eager off-Main legacy file
 * migration, and that Keystore crypto never runs on Android's main thread (#5002, #5056).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class LocalStoreFailureAndMainThreadSecurityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application get() = RuntimeEnvironment.getApplication()

    @After
    fun restoreTestKeys() {
        installLocalStoreTestKeys()
    }

    @Test
    fun cleanOrphansFailsClosedWhenKeystoreThrowsAndPreservesPicturesAndRecords() {
        val legacyPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val securePrefs =
            context.getSharedPreferences(ContactDetailsSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()

        val root = File(tempFolder.root, "fail-closed-pictures")
        val pngBytes = contactPicturePng(Color.GREEN)
        val initialStore = ContactPictureStore(ContactDetailsSecureStore.create(context, legacyPrefs), root)
        assertTrue(
            initialStore.save(
                account = ACCOUNT_A,
                contact = PUBKEY_A,
                nickname = "Saved",
                notes = "",
                change = ContactPictureChange.Replace(pngBytes),
            ) { true },
        )
        val encRef = checkNotNull(initialStore.reference(ACCOUNT_A, PUBKEY_A))
        val encFile = File(File(root, encRef.owner), encRef.fileName)
        assertTrue(encFile.isFile)

        ContactDetailsSecureStore.installKeyProvider(throwingKeyProvider())
        val lockedStore = ContactPictureStore(ContactDetailsSecureStore.create(context, legacyPrefs), root)
        lockedStore.cleanOrphans()
        assertTrue("encrypted picture file must survive cleanOrphans when Keystore throws", encFile.isFile)

        installLocalStoreTestKeys()
        val reopened = ContactPictureStore(ContactDetailsSecureStore.create(context, legacyPrefs), root)
        assertEquals(encRef, reopened.reference(ACCOUNT_A, PUBKEY_A))
        assertArrayEquals(pngBytes, reopened.read(encRef))
    }

    @Test
    fun chatFoldersFailClosedWhenKeystoreThrowsWithoutOverwritingStoredPayload() {
        val legacyFolders =
            context.getSharedPreferences(ChatFolderSecureStore.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedFolders =
            context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyFolders.edit().clear().commit()
        sealedFolders.edit().clear().commit()

        val writer = ChatFolderPreferences(context)
        assertNotNull(writer.createFolder(ACCOUNT_A, "Executive"))
        val originalPayload = checkNotNull(sealedFolders.getString("payload", null))

        ChatFolderSecureStore.installKeyProvider(throwingKeyProvider())
        val locked = ChatFolderPreferences(context)
        assertTrue(locked.foldersFor(ACCOUNT_A).isEmpty())
        assertFalse(locked.excludeChat(ACCOUNT_A, "any", GROUP_A))
        assertNull(locked.createFolder(ACCOUNT_A, "ShouldNotOverwrite"))
        assertFalse(locked.restoreDefaultFolders(ACCOUNT_A))
        assertEquals(originalPayload, sealedFolders.getString("payload", null))

        installLocalStoreTestKeys()
        val recovered = ChatFolderPreferences(context)
        assertTrue(recovered.foldersFor(ACCOUNT_A).any { it.name == "Executive" })
    }

    @Test
    fun wipeDeletesLegacyPlaintextKeysEvenWhenKeystoreThrows() {
        val mainPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val folderPrefs =
            context.getSharedPreferences(ChatFolderSecureStore.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
        val mutePrefs = context.getSharedPreferences("whitenoise.member_mute", Context.MODE_PRIVATE)
        mainPrefs.edit().clear().commit()
        folderPrefs.edit().clear().commit()
        mutePrefs.edit().clear().commit()

        val nickKey = checkNotNull(ContactNicknamePreferences.preferenceKey(ACCOUNT_A, PUBKEY_A))
        val notesKey = checkNotNull(ContactNotesPreferences.preferenceKey(ACCOUNT_A, PUBKEY_A))
        val hideKey = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT_A, GROUP_A))
        val muteEntry = checkNotNull(MemberMutePreferences.memberKeyOrNull(ACCOUNT_A, GROUP_A, PUBKEY_A))
        mainPrefs
            .edit()
            .putString(nickKey, "Plaintext Nick")
            .putString(notesKey, "Plaintext Note")
            .putStringSet(hideKey, setOf("deadbeef1234"))
            .commit()
        folderPrefs.edit().putString("cf:$ACCOUNT_A:folders", "[]").commit()
        mutePrefs.edit().putStringSet("mutedMembers", setOf(muteEntry)).commit()

        val throwing = throwingKeyProvider()
        ContactDetailsSecureStore.installKeyProvider(throwing)
        ChatFolderSecureStore.installKeyProvider(throwing)
        MessageHideSecureStore.installKeyProvider(throwing)
        MemberMutePreferences.installKeyProvider(throwing)

        val detailsStore = ContactDetailsSecureStore.create(context, mainPrefs)
        ContactNicknamePreferences.clearAllForAccount(detailsStore, ACCOUNT_A)
        ContactNotesPreferences.clearAllForAccount(detailsStore, ACCOUNT_A)
        ChatFolderPreferences(context).clearAllForAccount(ACCOUNT_A)
        MessageHidePreferences.clearAccount(MessageHideSecureStore.create(context, mainPrefs), ACCOUNT_A)
        MemberMutePreferences(context, deferLoad = true).clearAccount(ACCOUNT_A)

        assertFalse(mainPrefs.contains(nickKey))
        assertFalse(mainPrefs.contains(notesKey))
        assertFalse(mainPrefs.contains(hideKey))
        assertTrue(folderPrefs.all.isEmpty())
        assertTrue(mutePrefs.all.isEmpty())
    }

    @Test
    fun startupSweepsEagerlyMigrateLegacyPngPicturesAndLegacyM4aDrafts() {
        val mainPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val securePrefs =
            context.getSharedPreferences(ContactDetailsSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        mainPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()

        val pictureRoot = File(tempFolder.root, "eager-pictures")
        val pngBytes = contactPicturePng(Color.RED)
        val owner = sha256Hex(ACCOUNT_A)
        val contactDigest = sha256Hex(PUBKEY_A)
        val legacyPng = File(File(pictureRoot, owner), "22222222-2222-2222-2222-222222222222.png")
        legacyPng.parentFile!!.mkdirs()
        legacyPng.writeBytes(pngBytes)
        mainPrefs.edit().putString("$CONTACT_PICTURE_PREFIX$owner:$contactDigest", legacyPng.name).commit()

        val pictureStore = ContactPictureStore(ContactDetailsSecureStore.create(context, mainPrefs), pictureRoot)
        pictureStore.cleanOrphans()
        assertFalse("cleanOrphans must eagerly migrate legacy PNG", legacyPng.exists())
        val migratedRef = checkNotNull(pictureStore.reference(ACCOUNT_A, PUBKEY_A))
        assertTrue(migratedRef.fileName.endsWith(".enc"))
        assertArrayEquals(pngBytes, pictureStore.read(migratedRef))

        val draftRoot = File(tempFolder.root, "eager-drafts")
        val draftStore = VoiceDraftStore(draftRoot)
        val key = VoiceNoteKey(ACCOUNT_A, GROUP_A)
        val dir = draftStore.recordingDirectory(key)
        val fakeM4a = "ftypM4A legacy-draft".toByteArray(Charsets.UTF_8)
        val legacyM4a = File(dir, "take-55.m4a").apply { writeBytes(fakeM4a) }
        File(dir, "take.json").writeText(
            """{"v":1,"state":"review","file":"take-55.m4a","durationMs":1200,"stopReason":null}""",
        )

        draftStore.migrateLegacyDrafts()
        assertFalse("migrateLegacyDrafts must remove legacy plaintext M4A", legacyM4a.exists())
        val ready = draftStore.recover(key) as VoiceDraftRecovery.Ready
        val migratedFile = ready.draft.file
        assertTrue(migratedFile.name.endsWith(".enc"))
        assertArrayEquals(fakeM4a, VoiceDraftStore.readAudioBytes(migratedFile))
    }

    @Test
    fun voiceCommitNeverCallsKeystoreOnMain() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        VoiceDraftCipher.installKeyProvider(offMainOnlyKeyProvider(seed = 11))

        val voiceStore = VoiceDraftStore(File(tempFolder.root, "main-guard-voice"))
        val voiceKey = VoiceNoteKey(ACCOUNT_A, GROUP_A)
        var capturedHooks: VoiceRecorderHooks? = null
        var recordedError: Throwable? = null
        val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val owner =
                VoiceNoteSessionOwner(
                    store = voiceStore,
                    newController = { _, hooks ->
                        capturedHooks = hooks
                        VoiceRecordingController(
                            context = context,
                            outputDirectory = hooks.outputDirectory,
                            scope = ownerScope,
                            onPermissionRequest = hooks.onPermissionRequest,
                            onRecordingStarted = hooks.onRecordingStarted,
                            onRecordingComplete = hooks.onRecordingComplete,
                            onError = hooks.onError,
                            onAutomaticStop = hooks.onAutomaticStop,
                        )
                    },
                    presentError = { recordedError = it },
                    presentElsewhere = {},
                    scope = ownerScope,
                    io = Dispatchers.IO,
                )
            owner.bind(voiceKey) { true }
            val hooks = checkNotNull(capturedHooks)
            // Wait for bind's initial recovery to finish before creating a fresh `voice-*` take file.
            val recoveryDeadline = System.nanoTime() + 5_000_000_000L
            while (!hooks.onPermissionRequest() && System.nanoTime() < recoveryDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                LockSupport.parkNanos(10_000_000L)
            }
            assertTrue(hooks.onPermissionRequest())
            val rawRecording =
                File(voiceStore.recordingDirectory(voiceKey), "voice-main.m4a").apply {
                    writeBytes(minimalCleanM4aBytes("off-main-voice".toByteArray(Charsets.UTF_8)))
                }
            hooks.onRecordingComplete(rawRecording, 2_000L)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (owner.draft(voiceKey) == null && recordedError == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                LockSupport.parkNanos(10_000_000L)
            }
            recordedError?.let { throw AssertionError("unexpected voice error", it) }
            val published = checkNotNull(owner.draft(voiceKey))
            assertTrue(published.file.name.endsWith(".enc"))
        } finally {
            ownerScope.cancel()
        }
    }

    @Test
    fun memberMuteToggleAndChatFolderEditNeverCallKeystoreOnMain() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        MemberMutePreferences.installKeyProvider(offMainOnlyKeyProvider(seed = 12))
        ChatFolderSecureStore.installKeyProvider(offMainOnlyKeyProvider(seed = 13))

        val mutes = MemberMutePreferences(context, deferLoad = true)
        mutes.setMuted(ACCOUNT_A, GROUP_A, PUBKEY_A, muted = true)
        assertTrue(mutes.isMuted(ACCOUNT_A, GROUP_A, PUBKEY_A))
        mutes.awaitPendingWrites()
        val sealedMutes =
            context.getSharedPreferences(MemberMutePreferences.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        assertTrue(sealedMutes.contains("payload"))

        val folders = ChatFolderPreferences(context, asyncOnMain = true)
        folders.foldersFor(ACCOUNT_A)
        folders.awaitPendingWrites()
        val created = checkNotNull(folders.createFolder(ACCOUNT_A, "OffMain"))
        assertTrue(folders.setChatInFolder(ACCOUNT_A, created.id, GROUP_A, included = true))
        assertTrue(folders.excludeChat(ACCOUNT_A, created.id, GROUP_A))
        folders.awaitPendingWrites()
        val sealedFolders =
            context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        assertTrue(sealedFolders.contains("payload"))
    }

    @Test
    fun concurrentMigrateLegacyDraftsAndRecoverNeverLoseLegacyDraft() {
        val fakeM4a = "ftypM4A concurrent-legacy-draft".toByteArray(Charsets.UTF_8)
        repeat(8) { round ->
            val root = File(tempFolder.root, "concurrent-voice-$round")
            val storeA = VoiceDraftStore(root)
            val storeB = VoiceDraftStore(root)
            val key = VoiceNoteKey(ACCOUNT_A, GROUP_A)
            val dir = storeA.recordingDirectory(key)
            File(dir, "take-100.m4a").writeBytes(fakeM4a)
            File(dir, "take.json").writeText(
                """{"v":1,"state":"review","file":"take-100.m4a","durationMs":1500,"stopReason":null}""",
            )
            val start = CountDownLatch(1)
            val done = CountDownLatch(2)
            val t1 =
                Thread {
                    start.await()
                    storeA.migrateLegacyDrafts()
                    done.countDown()
                }
            val t2 =
                Thread {
                    start.await()
                    storeB.recover(key)
                    done.countDown()
                }
            t1.start()
            t2.start()
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            val ready = storeA.recover(key) as VoiceDraftRecovery.Ready
            val migratedFile = ready.draft.file
            assertTrue(migratedFile.isFile)
            assertTrue(migratedFile.name.endsWith(".enc"))
            assertArrayEquals(fakeM4a, VoiceDraftStore.readAudioBytes(migratedFile))
        }
    }

    @Test
    fun deferredMemberMutesSuppressMutedSenderBeforeExplicitWarm() =
        runBlocking {
            val writer = MemberMutePreferences(context, deferLoad = false)
            writer.setMuted(ACCOUNT_A, GROUP_A, PUBKEY_A, muted = true)
            writer.awaitPendingWrites()

            val deferred = MemberMutePreferences(context, deferLoad = true)
            deferred.awaitReady()
            assertTrue(deferred.isMuted(ACCOUNT_A, GROUP_A, PUBKEY_A))
        }

    @Test
    fun notificationGateAwaitsMemberMuteMigrationWithoutBlockingMain() =
        runBlocking {
            val (notificationManager, legacyMutes) = prepareMutedNotificationTestState()
            val migrationStarted = CountDownLatch(1)
            val allowMigration = CountDownLatch(1)
            MemberMutePreferences.installKeyProvider(
                blockingOffMainKeyProvider(seed = 21, entered = migrationStarted, release = allowMigration),
            )
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(AccountSummaryFfi("account-a", "self", true, false, false, true, false)),
                    groupIdHex = "group-a",
                    messageIdHex = "msg-muted-1",
                    previewText = "MUTED_SECRET_PREVIEW",
                    emitStartupNotification = false,
                )
            try {
                fixture.bootstrap()
                assertTrue(migrationStarted.await(5, TimeUnit.SECONDS))
                fixture.emitUpdate(fixture.update)
                fixture.awaitUpdateConsumed()
                pumpMainLooper()
                val mainResponsive = AtomicBoolean(false)
                Handler(Looper.getMainLooper()).post { mainResponsive.set(true) }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Main must stay responsive while awaiting mute migration", mainResponsive.get())
                assertTrue(notificationManager.activeNotifications.isEmpty())

                allowMigration.countDown()
                fixture.appState.memberMutePreferences.awaitReady()
                pumpMainLooper()
                assertTrue(notificationManager.activeNotifications.isEmpty())

                fixture.emitUpdate(
                    fixture.update.copy(
                        notificationKey = "startup:account-a:msg-unmuted-2",
                        messageIdHex = "msg-unmuted-2",
                        previewText = "UNMUTED_VISIBLE_PREVIEW",
                        sender = fixture.update.sender.copy(accountIdHex = "ff".repeat(32)),
                    ),
                )
                fixture.awaitNotificationPosted()
                val extras = notificationManager.activeNotifications.joinToString { it.notification.extras.toString() }
                assertTrue(extras.contains("UNMUTED_VISIBLE_PREVIEW"))
                assertFalse(extras.contains("MUTED_SECRET_PREVIEW"))
                assertTrue(legacyMutes.all.isEmpty())
            } finally {
                allowMigration.countDown()
                notificationManager.cancelAll()
                fixture.close()
            }
        }

    private suspend fun pumpMainLooper() {
        repeat(5) {
            delay(10L)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun prepareMutedNotificationTestState(): Pair<NotificationManager, SharedPreferences> {
        ConversationCardPostedRegistry.resetForTests()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.cancelAll()
        val legacyMutes = context.getSharedPreferences("whitenoise.member_mute", Context.MODE_PRIVATE)
        val sealedMutes =
            context.getSharedPreferences(MemberMutePreferences.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyMutes.edit().clear().commit()
        sealedMutes.edit().clear().commit()
        val mutedSender = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val entry = checkNotNull(MemberMutePreferences.memberKeyOrNull("account-a", "group-a", mutedSender))
        assertTrue(legacyMutes.edit().putStringSet("mutedMembers", setOf(entry)).commit())
        return notificationManager to legacyMutes
    }

    @Test
    fun folderWarmPausedAfterSnapshotDoesNotResurrectWipedAccountOrLegacyMigration() {
        val legacyFolders =
            context.getSharedPreferences(ChatFolderSecureStore.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedFolders =
            context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyFolders.edit().clear().commit()
        sealedFolders.edit().clear().commit()
        val legacyJson =
            """[{"id":"legacy-1","name":"LegacyWork","description":"","order":0,"showWhenEmpty":false}]"""
        assertTrue(
            legacyFolders
                .edit()
                .putString("cf:$ACCOUNT_A:folders", legacyJson)
                .putInt("cf:$ACCOUNT_A:v", 1)
                .commit(),
        )

        val folders = ChatFolderPreferences(context, asyncOnMain = true)
        val snapshotRead = CountDownLatch(1)
        val resumeWarm = CountDownLatch(1)
        folders.onWarmSnapshotReadForTest = {
            snapshotRead.countDown()
            assertTrue(resumeWarm.await(5, TimeUnit.SECONDS))
        }
        val warmThread = Thread { folders.warm(listOf(ACCOUNT_A)) }
        warmThread.start()
        assertTrue(snapshotRead.await(5, TimeUnit.SECONDS))

        assertTrue(folders.clearAllForAccount(ACCOUNT_A))
        resumeWarm.countDown()
        warmThread.join(5_000L)
        assertFalse(warmThread.isAlive)

        assertFalse("wiped account must not be republished after warm", ACCOUNT_A in folders.state.value)
        assertTrue("legacy plaintext keys must stay cleared after warm", legacyFolders.all.isEmpty())
        val diskEntries = ChatFolderSecureStore.create(context, legacyFolders).readAllLocked()
        assertTrue(
            "wiped account must not have legacy migration or seeded keys written back",
            diskEntries.keys.none { chatFolderAccountFromKey(it) == ACCOUNT_A },
        )
    }

    @Test
    fun otherChatVoiceMigrationDoesNotBlockMainDraftAcknowledgeOrDiscard() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val root = File(tempFolder.root, "per-chat-lock-voice")
        val voiceStore = VoiceDraftStore(root)
        val visibleChat = VoiceNoteKey(ACCOUNT_A, GROUP_A)
        val otherChat = VoiceNoteKey(ACCOUNT_A, GROUP_B)

        val visibleRaw =
            File(voiceStore.recordingDirectory(visibleChat), "voice-visible.m4a").apply {
                writeBytes(minimalCleanM4aBytes("visible-draft".toByteArray(Charsets.UTF_8)))
            }
        val visibleDraft =
            checkNotNull(voiceStore.commit(visibleChat, visibleRaw, 2_500L, VoiceRecordingStopReason.LimitReached))
        val otherDir = voiceStore.recordingDirectory(otherChat)
        val otherBytes = "ftypM4A other-chat-legacy".toByteArray(Charsets.UTF_8)
        File(otherDir, "take-200.m4a").writeBytes(otherBytes)
        File(otherDir, "take.json").writeText(
            """{"v":1,"state":"review","file":"take-200.m4a","durationMs":1800,"stopReason":null}""",
        )

        val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val migrationStarted = CountDownLatch(1)
        val allowMigration = CountDownLatch(1)
        try {
            val owner = newVoiceOwner(voiceStore, ownerScope)
            owner.bind(visibleChat) { true }
            val recoverDeadline = System.nanoTime() + 5_000_000_000L
            while (owner.draft(visibleChat) == null && System.nanoTime() < recoverDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                LockSupport.parkNanos(10_000_000L)
            }
            assertEquals(visibleDraft, owner.draft(visibleChat))

            VoiceDraftCipher.installKeyProvider(
                blockingOffMainKeyProvider(seed = 22, entered = migrationStarted, release = allowMigration),
            )
            val migrationThread = Thread { voiceStore.migrateLegacyDrafts() }
            migrationThread.start()
            assertTrue(migrationStarted.await(5, TimeUnit.SECONDS))

            owner.acknowledgeStop(visibleChat)
            assertNull(owner.draft(visibleChat)?.stopReason)
            assertTrue(owner.consume(visibleChat, visibleDraft.file))
            assertNull(owner.draft(visibleChat))
            val unlinkDeadline = System.nanoTime() + 5_000_000_000L
            while (visibleDraft.file.exists() && System.nanoTime() < unlinkDeadline) {
                LockSupport.parkNanos(10_000_000L)
            }
            assertFalse(visibleDraft.file.exists())
            assertTrue("other chat migration should still be running", migrationThread.isAlive)
            assertEquals("other chat migration should still be held", 1L, allowMigration.count)

            allowMigration.countDown()
            migrationThread.join(5_000L)
            assertFalse(migrationThread.isAlive)
            val otherReady = voiceStore.recover(otherChat) as VoiceDraftRecovery.Ready
            val migratedFile = otherReady.draft.file
            assertTrue(migratedFile.name.endsWith(".enc"))
            val decrypted = runBlocking(Dispatchers.IO) { VoiceDraftStore.readAudioBytes(migratedFile) }
            assertArrayEquals(otherBytes, decrypted)
        } finally {
            allowMigration.countDown()
            ownerScope.cancel()
        }
    }

    private fun newVoiceOwner(
        store: VoiceDraftStore,
        scope: CoroutineScope,
    ): VoiceNoteSessionOwner =
        VoiceNoteSessionOwner(
            store = store,
            newController = { _, hooks ->
                VoiceRecordingController(
                    context = context,
                    outputDirectory = hooks.outputDirectory,
                    scope = scope,
                    onPermissionRequest = hooks.onPermissionRequest,
                    onRecordingStarted = hooks.onRecordingStarted,
                    onRecordingComplete = hooks.onRecordingComplete,
                    onError = hooks.onError,
                    onAutomaticStop = hooks.onAutomaticStop,
                )
            },
            presentError = { throw AssertionError("unexpected voice error", it) },
            presentElsewhere = {},
            scope = scope,
            io = Dispatchers.IO,
        )

    private fun blockingOffMainKeyProvider(
        seed: Byte,
        entered: CountDownLatch,
        release: CountDownLatch,
    ): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (seed + it).toByte() }, "AES")

            override fun secretKey(): SecretKey {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    throw AssertionError("Keystore keyProvider must not be called on the main thread")
                }
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "timed out waiting for migration release" }
                return key
            }
        }

    private fun throwingKeyProvider(): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            override fun secretKey(): SecretKey = throw GeneralSecurityException("Keystore unavailable")
        }

    private fun offMainOnlyKeyProvider(seed: Byte): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (seed + it).toByte() }, "AES")

            override fun secretKey(): SecretKey {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    throw AssertionError("Keystore keyProvider must not be called on the main thread")
                }
                return key
            }
        }

    private fun sha256Hex(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val ACCOUNT_A = "account-alpha"
        val PUBKEY_A = "aa".repeat(32)
        val GROUP_A = "cc".repeat(32)
        val GROUP_B = "dd".repeat(32)
    }
}
