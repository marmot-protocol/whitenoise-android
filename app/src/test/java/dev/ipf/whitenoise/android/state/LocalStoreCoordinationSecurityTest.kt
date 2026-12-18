package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.VoiceNoteSessionOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Verifies account-scoped chat-folder wipe fencing and fenced voice-draft startup migration (#5002, #5056).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalStoreCoordinationSecurityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Application get() = RuntimeEnvironment.getApplication()

    @After
    fun restoreTestKeys() {
        installLocalStoreTestKeys()
    }

    @Test
    fun removeAccountsForUnrelatedAccountPreservesQueuedFolderEditForSurvivingAccount() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        clearFolderStores()

        val folders = ChatFolderPreferences(context, asyncOnMain = true)
        folders.foldersFor(ACCOUNT_B)
        folders.awaitPendingWrites()

        val queueBlocked = CountDownLatch(1)
        val releaseQueue = CountDownLatch(1)
        folders.secureStore.enqueueRead {
            queueBlocked.countDown()
            assertTrue(releaseQueue.await(5, TimeUnit.SECONDS))
        }
        assertTrue(queueBlocked.await(5, TimeUnit.SECONDS))

        assertNotNull(folders.createFolder(ACCOUNT_B, "SurvivingEdit"))
        val reconcileThread = Thread { folders.removeAccounts { it == ACCOUNT_A } }
        reconcileThread.start()
        awaitThreadWaiting(reconcileThread)

        releaseQueue.countDown()
        reconcileThread.join(5_000L)
        assertFalse(reconcileThread.isAlive)
        folders.awaitPendingWrites()

        val reopened = ChatFolderPreferences(context)
        assertTrue(
            "queued folder edit for surviving account must survive unrelated removeAccounts",
            reopened.foldersFor(ACCOUNT_B).any { it.name == "SurvivingEdit" },
        )
    }

    @Test
    fun lateQueuedFolderEditForWipedAccountDoesNotResurrectAfterRemoval() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val legacyFolders = clearFolderStores()

        val folders = ChatFolderPreferences(context, asyncOnMain = true)
        folders.foldersFor(ACCOUNT_A)
        folders.awaitPendingWrites()

        val firstBlocked = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        folders.secureStore.enqueueRead {
            firstBlocked.countDown()
            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
        }
        assertTrue(firstBlocked.await(5, TimeUnit.SECONDS))

        val removeThread = Thread { folders.removeAccounts { it == ACCOUNT_A } }
        removeThread.start()
        awaitThreadWaiting(removeThread)

        val releaseSecond = CountDownLatch(1)
        folders.secureStore.enqueueRead { assertTrue(releaseSecond.await(5, TimeUnit.SECONDS)) }
        assertNotNull(folders.createFolder(ACCOUNT_A, "LateWipedEdit"))

        releaseFirst.countDown()
        removeThread.join(5_000L)
        assertFalse(removeThread.isAlive)

        releaseSecond.countDown()
        folders.awaitPendingWrites()

        val diskEntries = ChatFolderSecureStore.create(context, legacyFolders).readAllLocked()
        assertTrue(
            "late queued edit for wiped account must not resurrect keys on disk",
            diskEntries.keys.none { chatFolderAccountFromKey(it) == ACCOUNT_A },
        )
    }

    @Test
    fun folderWarmMigrationSurvivesDiscardedApply() {
        val backing = context.getSharedPreferences("apply-discard-folder-test", Context.MODE_PRIVATE)
        backing.edit().clear().commit()
        val discarding = ApplyDiscardingPreferences(backing)
        val legacyJson = """[{"id":"custom-1","name":"ApplySafe","description":"","order":0,"showWhenEmpty":false}]"""
        assertTrue(
            discarding
                .edit()
                .putString("cf:$ACCOUNT_A:folders", legacyJson)
                .putInt("cf:$ACCOUNT_A:v", 1)
                .commit(),
        )

        val folders = ChatFolderPreferences(context, preferences = discarding)
        folders.warm(listOf(ACCOUNT_A))

        assertFalse(discarding.contains("cf:$ACCOUNT_A:folders"))
        assertTrue(discarding.contains("payload"))
        val reopened = ChatFolderPreferences(context, preferences = discarding)
        assertTrue(reopened.foldersFor(ACCOUNT_A).any { it.name == "ApplySafe" })
    }

    @Test
    fun notificationProfilesRecoverAfterInitialKeystoreFailureWithoutOverwritingExisting() {
        val legacyPrefs =
            context.getSharedPreferences(NotificationProfilePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedPrefs =
            context.getSharedPreferences(NotificationProfilePreferences.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().commit()
        sealedPrefs.edit().clear().commit()

        val failKey = AtomicBoolean(false)
        NotificationProfilePreferences.installKeyProvider(toggleableKeyProvider(seed = 31, fail = failKey))
        val initial = NotificationProfilePreferences(context)
        val existing =
            NotificationProfile(
                id = "profile-existing",
                name = "ExistingFocus",
                allowedChats = setOf(NotificationProfileChat(ACCOUNT_A, GROUP_A)),
                allowMentions = false,
                schedule = null,
                createdAtMs = 1_000L,
                emoji = "🎯",
            )
        assertTrue(initial.save(existing))

        failKey.set(true)
        val reopened = NotificationProfilePreferences(context)
        val initialProfiles = reopened.state.value.profiles
        assertTrue(initialProfiles.isEmpty())
        val added =
            NotificationProfile(
                id = "profile-new",
                name = "NewFocus",
                allowedChats = emptySet(),
                allowMentions = true,
                schedule = null,
                createdAtMs = 2_000L,
                emoji = "🌙",
            )
        assertFalse("mutate must fail closed while Keystore is unavailable", reopened.save(added))
        assertThrows(IllegalStateException::class.java) {
            reopened.removeAccounts(AccountResidueMatch.departing(ACCOUNT_A, null))
        }

        failKey.set(false)
        assertTrue(reopened.save(added))

        val verified = NotificationProfilePreferences(context)
        val persistedProfiles = verified.state.value.profiles
        val names = persistedProfiles.mapTo(HashSet()) { it.name }
        assertTrue("previously stored profile must survive recovery", "ExistingFocus" in names)
        assertTrue("newly saved profile must persist after recovery", "NewFocus" in names)
    }

    @Test
    fun messageHideFailsClosedWhenKeystoreThrowsAndPreservesPriorHidesOnRecovery() {
        val mainPrefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val sealedPrefs =
            context.getSharedPreferences(MessageHideSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        mainPrefs.edit().clear().commit()
        sealedPrefs.edit().clear().commit()

        val failKey = AtomicBoolean(false)
        MessageHideSecureStore.installKeyProvider(toggleableKeyProvider(seed = 32, fail = failKey))
        val store = MessageHideSecureStore.create(context, mainPrefs)
        assertEquals(setOf(MSG_A), MessageHidePreferences.hideMessage(store, ACCOUNT_A, GROUP_A, MSG_A))

        failKey.set(true)
        assertNull(
            "hideMessage must refuse to write when read fails",
            MessageHidePreferences.hideMessage(store, ACCOUNT_A, GROUP_A, MSG_B),
        )

        failKey.set(false)
        val afterRecovery = MessageHidePreferences.hideMessage(store, ACCOUNT_A, GROUP_A, MSG_B)
        assertEquals(setOf(MSG_A, MSG_B), afterRecovery)
        val reopened = MessageHideSecureStore.create(context, mainPrefs)
        assertEquals(setOf(MSG_A, MSG_B), MessageHidePreferences.readHiddenMessageIds(reopened, ACCOUNT_A, GROUP_A))
    }

    @Test
    fun folderWarmPausedAfterSnapshotStillPublishesSurvivingAccountWhenAnotherAccountWipes() {
        val legacyFolders = clearFolderStores()
        val legacyA = """[{"id":"legacy-a","name":"LegacyA","description":"","order":0,"showWhenEmpty":false}]"""
        val legacyB = """[{"id":"legacy-b","name":"LegacyB","description":"","order":0,"showWhenEmpty":false}]"""
        assertTrue(
            legacyFolders
                .edit()
                .putString("cf:$ACCOUNT_A:folders", legacyA)
                .putInt("cf:$ACCOUNT_A:v", 1)
                .putString("cf:$ACCOUNT_B:folders", legacyB)
                .putInt("cf:$ACCOUNT_B:v", 1)
                .commit(),
        )

        val folders = ChatFolderPreferences(context, asyncOnMain = true)
        val snapshotRead = CountDownLatch(1)
        val resumeWarm = CountDownLatch(1)
        folders.onWarmSnapshotReadForTest = {
            snapshotRead.countDown()
            assertTrue(resumeWarm.await(5, TimeUnit.SECONDS))
        }
        val warmThread = Thread { folders.warm(listOf(ACCOUNT_A, ACCOUNT_B)) }
        warmThread.start()
        assertTrue(snapshotRead.await(5, TimeUnit.SECONDS))

        folders.removeAccounts { it == ACCOUNT_A }
        resumeWarm.countDown()
        warmThread.join(5_000L)
        assertFalse(warmThread.isAlive)

        assertFalse("wiped account must not publish", ACCOUNT_A in folders.state.value)
        val survivingState = checkNotNull(folders.state.value[ACCOUNT_B])
        assertTrue(survivingState.folders.any { it.name == "LegacyB" })
        assertTrue(legacyFolders.all.isEmpty())
        val diskEntries = ChatFolderSecureStore.create(context, legacyFolders).readAllLocked()
        assertTrue(diskEntries.keys.none { chatFolderAccountFromKey(it) == ACCOUNT_A })
        assertTrue(diskEntries.keys.any { chatFolderAccountFromKey(it) == ACCOUNT_B })
    }

    @Test
    fun voiceNoteSessionOwnerMigrateLegacyDraftsSkipsFencedChatAndMigratesPlainChat() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val root = File(tempFolder.root, "fenced-owner-migration")
        val fencedChat = VoiceNoteKey(ACCOUNT_A, GROUP_A)
        val plainChat = VoiceNoteKey(ACCOUNT_A, GROUP_B)
        var fencedName = ""
        val voiceStore = VoiceDraftStore(root, evictionPending = { it == fencedName })
        fencedName = voiceStore.chatName(fencedChat)

        val fencedDir = voiceStore.recordingDirectory(fencedChat)
        val fencedLegacy = File(fencedDir, "take-10.m4a").apply { writeBytes("ftypM4A fenced".toByteArray()) }
        File(fencedDir, "take.json").writeText(
            """{"v":1,"state":"review","file":"take-10.m4a","durationMs":1100,"stopReason":null}""",
        )

        val plainDir = voiceStore.recordingDirectory(plainChat)
        val plainBytes = "ftypM4A plain-chat".toByteArray(Charsets.UTF_8)
        val plainLegacy = File(plainDir, "take-20.m4a").apply { writeBytes(plainBytes) }
        File(plainDir, "take.json").writeText(
            """{"v":1,"state":"review","file":"take-20.m4a","durationMs":1400,"stopReason":null}""",
        )

        val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val owner = newVoiceOwner(voiceStore, ownerScope)
            owner.migrateLegacyDrafts()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (plainLegacy.exists() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                LockSupport.parkNanos(10_000_000L)
            }
            assertFalse("plain chat legacy M4A must be migrated", plainLegacy.exists())
            assertTrue("fenced chat must keep its legacy M4A", fencedLegacy.isFile)
            val fencedEncrypted = fencedDir.listFiles { file -> file.name.endsWith(".enc") }.orEmpty()
            assertTrue("fenced chat must not be encrypted while fenced", fencedEncrypted.isEmpty())

            val ready = voiceStore.recover(plainChat) as VoiceDraftRecovery.Ready
            val migratedFile = ready.draft.file
            assertTrue(migratedFile.name.endsWith(".enc"))
            assertArrayEquals(plainBytes, VoiceDraftStore.readAudioBytes(migratedFile))
        } finally {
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

    private fun awaitThreadWaiting(thread: Thread) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (thread.state != Thread.State.WAITING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(2_000_000L)
        }
        assertEquals(Thread.State.WAITING, thread.state)
    }

    private fun toggleableKeyProvider(
        seed: Byte,
        fail: AtomicBoolean,
    ): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (seed + it).toByte() }, "AES")

            override fun secretKey(): SecretKey {
                if (fail.get()) throw GeneralSecurityException("Keystore temporarily unavailable")
                return key
            }
        }

    private fun clearFolderStores(): SharedPreferences {
        val legacyFolders =
            context.getSharedPreferences(ChatFolderSecureStore.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
        val sealedFolders =
            context.getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        legacyFolders.edit().clear().commit()
        sealedFolders.edit().clear().commit()
        return legacyFolders
    }

    private companion object {
        const val ACCOUNT_A = "account-alpha"
        const val ACCOUNT_B = "account-beta"
        val GROUP_A = "cc".repeat(32)
        val GROUP_B = "dd".repeat(32)
        val MSG_A = "11".repeat(32)
        val MSG_B = "22".repeat(32)
    }
}

/** SharedPreferences wrapper whose `apply()` discards edits (simulating process death before deferred flush). */
private class ApplyDiscardingPreferences(
    private val delegate: SharedPreferences,
) : SharedPreferences by delegate {
    override fun edit(): SharedPreferences.Editor = DiscardingEditor(delegate.edit())

    private class DiscardingEditor(
        private val editor: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by editor {
        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor = apply { editor.putString(key, value) }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }

        override fun putInt(
            key: String?,
            value: Int,
        ): SharedPreferences.Editor = apply { editor.putInt(key, value) }

        override fun putLong(
            key: String?,
            value: Long,
        ): SharedPreferences.Editor = apply { editor.putLong(key, value) }

        override fun putFloat(
            key: String?,
            value: Float,
        ): SharedPreferences.Editor = apply { editor.putFloat(key, value) }

        override fun putBoolean(
            key: String?,
            value: Boolean,
        ): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }

        override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }

        override fun clear(): SharedPreferences.Editor = apply { editor.clear() }

        override fun commit(): Boolean = editor.commit()

        override fun apply() {
            // Intentionally discarded to simulate process death before deferred SharedPreferences flush.
        }
    }
}
