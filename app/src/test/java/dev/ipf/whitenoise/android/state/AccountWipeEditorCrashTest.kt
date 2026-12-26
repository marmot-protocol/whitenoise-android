package dev.ipf.whitenoise.android.state

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.media.editor.EditorAttachmentSession
import dev.ipf.whitenoise.android.media.editor.EditorSessionPhase
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStageResult
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.InMemoryEditorPayloads
import dev.ipf.whitenoise.android.media.editor.InMemoryEditorStrings
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy

/**
 * Ends the process at each step of Sign Out & Wipe around the photo-editor cleanup. The next start must remove the
 * wiped account's sessions and originals, and must keep them when the account was never removed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AccountWipeEditorCrashTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val sessionRecords = InMemoryEditorStrings()
    private val sourceRecords = InMemoryEditorStrings()
    private val payloads = InMemoryEditorPayloads()

    /** Clears any registered picker stream after each test. */
    @After
    fun clearPickerStreams() = ShadowContentResolver.reset()

    /** A crash immediately after native account removal finishes deleting the wiped profile's originals on restart. */
    @Test
    fun aCrashRightAfterTheNativeRemovalStillRemovesTheOriginals() {
        crashAfterRemoval {}
    }

    /** A crash after session removal still deletes the wiped profile's originals on restart. */
    @Test
    fun aCrashAfterTheSessionsAreRemovedStillRemovesTheOriginals() {
        crashAfterRemoval { state -> assertTrue(state.editorSessionStore.removeAccount(WIPED)) }
    }

    /** A crash after editor purge but before clearing the wipe record settles the record cleanly on restart. */
    @Test
    fun aCrashBeforeTheCleanupRecordIsSettledStillSettlesIt() {
        crashAfterRemoval { state -> assertTrue(state.purgeWipedAccountEditorState(WIPED).complete) }
    }

    /** With its only account gone the phone lists none, and the record alone says whose originals to delete. */
    @Test
    fun aCrashWhileWipingTheOnlyAccountStillRemovesTheOriginals() =
        runBlocking {
            seedPhotoEdits(WIPED)
            assertTrue(open(WIPED).prepareAccountWipeCleanup(WIPED, null, retireSession = false))

            val restarted = open().apply { reconcileResidue() }

            assertEquals(emptySet<Any>(), restarted.editorSessionStore.attachmentKeys())
            assertEquals(emptySet<String>(), payloads.values.keys)
            assertEquals(emptySet<String>(), sourceRecords.values.keys)
        }

    /** A crash before native removal whose later account list omits the profile due to a read error keeps all files. */
    @Test
    fun anUnreadableAccountMissingFromTheListKeepsItsOriginalsAndVoiceDrafts() =
        runBlocking {
            seedPhotoEdits(WIPED, SURVIVING)
            val voiceDrafts = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
            val voiceKey = VoiceNoteKey(WIPED, "aa11bb22")
            val capture =
                voiceDrafts
                    .recordingDirectory(voiceKey)
                    .resolve("voice.m4a")
                    .apply { writeBytes(minimalCleanM4aBytes()) }
            val voiceFile = checkNotNull(voiceDrafts.commit(voiceKey, capture, 1_500L, stopReason = null)).file
            assertTrue(voiceFile.exists())
            assertTrue(open(WIPED, SURVIVING).prepareAccountWipeCleanup(WIPED, null, retireSession = false))

            val unreadable =
                openWithLookup(SURVIVING) { throw MarmotKitException.TransportClosed() }
            unreadable.reconcileResidue()

            unreadable.assertKept(WIPED)
            unreadable.assertKept(SURVIVING)
            assertTrue(voiceFile.exists())
            assertTrue(unreadable.readAccountWipeCleanup { hasRecord(WIPED) })

            val confirmed =
                openWithLookup(SURVIVING) { account -> throw MarmotKitException.UnknownAccount(account) }
            confirmed.reconcileResidue()

            assertFalse(confirmed.readAccountWipeCleanup { hasRecord(WIPED) })
            assertNull(payloads.values[WIPED])
            assertFalse(voiceFile.exists())
            confirmed.assertKept(SURVIVING)
        }

    /** The native removal never happened, so the account keeps its drafts and originals on every later start. */
    @Test
    fun aCrashBeforeTheNativeRemovalKeepsTheOriginals() =
        runBlocking {
            seedPhotoEdits()
            assertTrue(open(WIPED, SURVIVING).prepareAccountWipeCleanup(WIPED, null, retireSession = false))

            val restarted = open(WIPED, SURVIVING).apply { reconcileResidue() }

            restarted.assertKept(WIPED)
            restarted.assertKept(SURVIVING)
        }

    /** A wipe MarmotKit refused leaves no cleanup behind that a later start could run against the kept account. */
    @Test
    fun aRefusedWipeKeepsTheOriginals() =
        runBlocking {
            seedPhotoEdits()
            val state = open(WIPED, SURVIVING)
            assertTrue(state.prepareAccountWipeCleanup(WIPED, null, retireSession = false))
            state.discardRejectedAccountWipeCleanup(WIPED, retireSession = false)
            assertFalse(state.readAccountWipeCleanup { hasRecord(WIPED) })

            val restarted = open(WIPED, SURVIVING).apply { reconcileResidue() }

            restarted.assertKept(WIPED)
            restarted.assertKept(SURVIVING)
        }

    /** The normal wipe removes the originals before its record settles, not in a later step a crash could skip. */
    @Test
    fun settlingTheCleanupRecordMeansTheOriginalsAreGone() =
        runBlocking {
            seedPhotoEdits()
            val state = open(WIPED, SURVIVING)
            assertTrue(state.prepareAccountWipeCleanup(WIPED, null, retireSession = false))

            assertNull(state.wipeDecryptedMediaFromDisk(WIPED, retireSession = false))

            assertNull(payloads.values[WIPED])
            state.assertKept(SURVIVING)
        }

    /** A surviving profile's in-flight photo pick keeps its original if a wipe retry runs before the pick commits. */
    @Test
    fun anInFlightPhotoPickSurvivesAConcurrentWipeRetry() =
        runBlocking {
            seedPhotoEdits(WIPED)
            assertTrue(open(WIPED, SURVIVING).prepareAccountWipeCleanup(WIPED, null, retireSession = false))

            val restarted = open(SURVIVING)
            val bytes = pngBytes()
            val uri = Uri.parse("content://photo-editor/in-flight-pick")
            shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
            val gateway = InMemoryMessageDraftGateway()
            val stager =
                PhotoDraftStager(
                    contentResolver = context.contentResolver,
                    sources = restarted.editorSourceStore,
                    sessions = restarted.editorSessionStore,
                    renderer =
                        PhotoEditorRenderer(
                            renderDispatcher = Dispatchers.Unconfined,
                            memoryBudgetBytes = { Long.MAX_VALUE },
                        ),
                    drafts = MessageDraftRepository(gateway, restarted.editorSessionStore, Dispatchers.Unconfined),
                    ioDispatcher = Dispatchers.Unconfined,
                )

            var wipeRan = false
            val staged =
                stager.stage(
                    uri = uri,
                    attachmentSlotId = "slot-1",
                    accountRef = SURVIVING,
                    groupIdHex = "aa11bb22",
                    quality = MediaQuality.Standard,
                    beforeCommit = {
                        wipeRan = true
                        restarted.reconcileResidue()
                    },
                )

            assertTrue(
                "expected Success, got $staged (wipeRan=$wipeRan, keys=${payloads.values.keys})",
                staged is PhotoDraftStageResult.Success,
            )
            val success = staged as PhotoDraftStageResult.Success
            assertTrue(wipeRan)
            assertFalse(restarted.readAccountWipeCleanup { hasRecord(WIPED) })
            assertNull(payloads.values[WIPED])
            assertArrayEquals(bytes, restarted.editorSourceStore.bytes(success.photo.sourceLeaseId))
        }

    /** Builds a small valid PNG for in-flight photo staging tests. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xFF336699.toInt())
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Prepares a wipe, runs [progress] as the part that finished, then restarts without the removed account. */
    private fun crashAfterRemoval(progress: (WhiteNoiseAppState) -> Unit) =
        runBlocking {
            seedPhotoEdits()
            val interrupted = open(WIPED, SURVIVING)
            assertTrue(interrupted.prepareAccountWipeCleanup(WIPED, null, retireSession = false))
            progress(interrupted)

            val restarted = open(SURVIVING).apply { reconcileResidue() }

            assertFalse(restarted.readAccountWipeCleanup { hasRecord(WIPED) })
            assertFalse(checkNotNull(restarted.editorSessionStore.attachmentKeys()).any { it.first == WIPED })
            assertNull(payloads.values[WIPED])
            assertNull(sourceRecords.values[WIPED])
            restarted.assertKept(SURVIVING)
        }

    /** Gives each of [owners] one saved photo edit, whose original carries the account's name as its lease id. */
    private fun seedPhotoEdits(vararg owners: String = arrayOf(WIPED, SURVIVING)) {
        val ids = owners.iterator()
        val sources = EditorSourceStore(payloads, sourceRecords, newId = ids::next)
        val sessions = EditorSessionStore(sessionRecords)
        owners.forEachIndexed { index, owner ->
            val lease = (sources.stageBytes(byteArrayOf(index.toByte())) as EditorSourceStageResult.Success).lease
            assertEquals(owner, lease.id)
            assertTrue(sessions.savePending(photoEdit(owner)))
        }
        val saved = checkNotNull(EditorSessionStore(sessionRecords).attachmentKeys())
        assertEquals(owners.toList(), saved.map { it.first })
    }

    /** Builds one pending photo edit session for [owner]. */
    private fun photoEdit(owner: String) =
        EditorAttachmentSession(
            accountRef = owner,
            groupIdHex = "aa11bb22",
            attachmentId = "photo",
            attachmentDigest = "d".repeat(64),
            sourceLeaseId = owner,
            qualityPreference = "standard",
            recipe = PhotoEditRecipe.Original,
            phase = EditorSessionPhase.Pending,
            updatedAtMs = 1L,
        )

    /** Opens the app over the same storage, as a new process with [labels] signed in does. */
    private fun open(vararg labels: String): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = labels.map { StateRecords.accountSummary(label = it, accountIdHex = "id-$it") },
                activeAccountRef = labels.lastOrNull(),
            )
        state.replaceStore("editorSessionStore", EditorSessionStore(sessionRecords))
        state.replaceStore("editorSourceStore", EditorSourceStore(payloads, sourceRecords))
        return state
    }

    /** Opens the app with a fake native runtime whose `accountNip65Relays` runs [onLookup]. */
    private fun openWithLookup(
        vararg labels: String,
        onLookup: (String) -> List<String>,
    ): WhiteNoiseAppState {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "accountNip65Relays" -> onLookup(arguments?.firstOrNull() as? String ?: "")
                    "toString" -> "AccountWipeEditorCrashMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = labels.map { StateRecords.accountSummary(label = it, accountIdHex = "id-$it") },
                activeAccountRef = labels.lastOrNull(),
                initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
            )
        state.replaceStore("editorSessionStore", EditorSessionStore(sessionRecords))
        state.replaceStore("editorSourceStore", EditorSourceStore(payloads, sourceRecords))
        return state
    }

    /** Injects an in-memory [store] onto [field] of [WhiteNoiseAppState] for crash testing. */
    private fun WhiteNoiseAppState.replaceStore(
        field: String,
        store: Any,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredField(field)
            .apply { isAccessible = true }
            .set(this, store)
    }

    /** Runs the retry a start performs once the native account list is confirmed, and waits for it to end. */
    private suspend fun WhiteNoiseAppState.reconcileResidue() {
        val root = mutationsScope.coroutineContext.job
        val earlier = root.children.toSet()
        retryAccountWipeCleanup(accounts, accountListLifetime.advance())
        (root.children.toSet() - earlier).joinAll()
    }

    /** Asserts that [owner]'s session and original photo bytes remain intact. */
    private fun WhiteNoiseAppState.assertKept(owner: String) {
        val keys = checkNotNull(editorSessionStore.attachmentKeys())
        assertNotNull(keys.firstOrNull { it.first == owner })
        assertNotNull(editorSourceStore.bytes(owner))
    }

    private companion object {
        const val WIPED = "wiped-account"
        const val SURVIVING = "surviving-account"
    }
}
