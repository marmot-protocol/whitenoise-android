package dev.ipf.whitenoise.android.state

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.editor.EDITOR_SOURCE_DIRECTORY
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitter
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.media.editor.editorDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.UUID

/** ACC-028. Run the two methods in order with a force-stop and cold launch of the disposable app between them. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class AccountWipePhotoRecoveryDeviceTest {
    /** Commits native removal while Carol's cleanup record and both originals remain on disk. */
    @Test
    fun prepareAfterNativeRemovalBeforeEditorCleanup() =
        runBlocking {
            val application = disposableApplication()
            val app = application.appState
            val receipt = application.getSharedPreferences(RECEIPT, Context.MODE_PRIVATE)
            withTimeout(PREPARE_TIMEOUT_MS) {
                withContext(Dispatchers.Main) { app.bootstrap() }
                assertEquals(AppPhase.Onboarding, app.phase)
                assertTrue("Only a fresh disposable install may be used", app.nativeAccounts().isEmpty())
                assertTrue(receipt.all.isEmpty())
                assertTrue(application.sourceFiles().isEmpty())

                val alice = createEditedDraft(app, "ACC-028 Alice", Color.RED, Color.GREEN)
                val aliceFiles = application.sourceFiles()
                assertEquals(2, aliceFiles.size)
                val carol = createEditedDraft(app, "ACC-028 Carol", Color.BLUE, Color.YELLOW)
                val carolFiles = application.sourceFiles() - aliceFiles
                assertEquals(2, carolFiles.size)
                assertEquals(
                    "Both profiles must be present before the wipe",
                    setOf(alice.account, carol.account),
                    app.nativeAccounts(),
                )

                wipeThroughNativeRemoval(app, carol.account)
                assertEquals("The wipe must stop after native removal", setOf(alice.account), app.nativeAccounts())
                assertEquals(aliceFiles + carolFiles, application.sourceFiles())
                assertEquals(alice.leases + carol.leases, app.editorSessionStore.sourceLeaseReferenceCounts()?.keys)
                assertTrue(
                    receipt
                        .edit()
                        .putInt("pid", Process.myPid())
                        .putString("alice", alice.account)
                        .putString("aliceGroup", alice.group)
                        .putStringSet("aliceFiles", aliceFiles)
                        .putStringSet("aliceLeases", alice.leases)
                        .putString("carol", carol.account)
                        .putStringSet("carolFiles", carolFiles)
                        .putStringSet("carolLeases", carol.leases)
                        .commit(),
                )
            }
        }

    /** A cold start removes Carol's journal, sessions and files while both of Alice's originals still open. */
    @Test
    fun restartsAndDeletesOnlyTheWipedAccountsEditedPhotoOriginals() =
        runBlocking {
            val application = disposableApplication()
            val app = application.appState
            val receipt = application.getSharedPreferences(RECEIPT, Context.MODE_PRIVATE)
            val alice = checkNotNull(receipt.getString("alice", null))
            val carol = checkNotNull(receipt.getString("carol", null))
            val aliceFiles = checkNotNull(receipt.getStringSet("aliceFiles", null))
            val carolFiles = checkNotNull(receipt.getStringSet("carolFiles", null))
            val carolLeases = checkNotNull(receipt.getStringSet("carolLeases", null))
            assertFalse("The app must be restarted between fixture phases", receipt.getInt("pid", 0) == Process.myPid())
            withTimeout(RECOVERY_TIMEOUT_MS) {
                withContext(Dispatchers.Main) { app.bootstrap() }
                while (app.readAccountWipeCleanup { hasRecord(carol) }) delay(100)
                assertEquals("Only Alice may remain after the cold launch", setOf(alice), app.nativeAccounts())
                val remainingFiles = application.sourceFiles()
                assertTrue("Both of Carol's payloads must be gone", carolFiles.intersect(remainingFiles).isEmpty())
                assertEquals("Only Alice's encrypted originals may remain", aliceFiles, remainingFiles)
                val aliceLeases = checkNotNull(receipt.getStringSet("aliceLeases", null))
                assertEquals(aliceLeases, app.editorSessionStore.sourceLeaseReferenceCounts()?.keys)
                carolLeases.forEach { assertNull(app.editorSourceStore.lease(it)) }
                assertAliceDraftOpens(app, alice, checkNotNull(receipt.getString("aliceGroup", null)))
            }
        }

    /** Calls the production journal and native wipe steps, leaving the following Android photo cleanup for relaunch. */
    private suspend fun wipeThroughNativeRemoval(
        app: WhiteNoiseAppState,
        account: String,
    ) {
        val shareAccount = app.accounts.single { it.label == account }.accountIdHex
        assertTrue(
            withContext(Dispatchers.Main) {
                app.prepareAccountWipeCleanup(account, shareAccount, retireSession = true)
            },
        )
        assertEditorCleanupOwed(app, account, removed = false)
        val outcome = withContext(Dispatchers.Main) { app.wipeAccountAndPurgeVoiceDrafts(account) }
        assertTrue("Native local cleanup must finish", outcome.localCleanup.completed)
        assertEditorCleanupOwed(app, account, removed = true)
    }

    /** The journal owes editor cleanup on both sides of the native confirmation. */
    private suspend fun assertEditorCleanupOwed(
        app: WhiteNoiseAppState,
        account: String,
        removed: Boolean,
    ) {
        val pending = checkNotNull(app.readAccountWipeCleanup { pendingFor(account) })
        assertTrue("The disk journal must owe editor cleanup", pending.editorPending)
        assertEquals("Only the successful native wipe confirms removal", removed, pending.removed)
    }

    /** Creates a self-owned chat, stages two unique originals and commits a visible edit on the first attachment. */
    private suspend fun createEditedDraft(
        app: WhiteNoiseAppState,
        title: String,
        firstColor: Int,
        secondColor: Int,
    ): FixtureDraft {
        val existing = app.nativeAccounts()
        withContext(Dispatchers.Main) { app.createIdentity() }
        val account = checkNotNull(app.activeAccountRef?.takeIf { it !in existing }) { "Identity creation failed" }
        val group = app.marmotIo { createGroup(account, title, emptyList(), null).requireCreatedGroupId() }
        val renderer = PhotoEditorRenderer()
        val stager =
            PhotoDraftStager(
                disposableApplication().contentResolver,
                app.editorSourceStore,
                app.editorSessionStore,
                renderer,
                app.messageDraftRepository,
            )
        val photos =
            listOf(firstColor, secondColor).map { color ->
                val original = photoBytes(color)
                val staged =
                    stager.stageBytes(original, UUID.randomUUID().toString(), account, group, MediaQuality.Standard)
                check(staged is PhotoDraftStageResult.Success) {
                    "Could not stage an editable draft photo: ${staged.javaClass.simpleName}"
                }
                staged.photo.also { assertArrayEquals(original, app.editorSourceStore.bytes(it.sourceLeaseId)) }
            }
        val first = photos.first()
        val edit =
            PhotoEditorCommitter(app.editorSourceStore, renderer, app.messageDraftRepository).commit(
                accountRef = account,
                groupIdHex = group,
                currentAttachment = first.attachment,
                expectedDigest = first.attachmentDigest,
                sourceLeaseId = first.sourceLeaseId,
                recipe = ROTATED,
                quality = MediaQuality.Standard,
            )
        check(edit is PhotoEditorCommitResult.Success && !edit.sessionRecoveryPending) { "The rotation must be saved" }
        return FixtureDraft(account, group, photos.map { it.sourceLeaseId }.toSet())
    }

    /** Reads the saved recipe and opens both original payloads through the production preview decoder. */
    private suspend fun assertAliceDraftOpens(
        app: WhiteNoiseAppState,
        account: String,
        group: String,
    ) {
        val repository = app.messageDraftRepository
        val descriptors = checkNotNull(repository.draft(account, group).getOrThrow()).mediaAttachments
        val draft =
            checkNotNull(repository.draftWithBodiesOf(account, group, descriptors.map { it.id }.toSet()).getOrThrow())
        assertEquals(2, draft.mediaAttachments.size)
        val renderer = PhotoEditorRenderer()
        val expectedPhotos = listOf(ROTATED to Color.RED, PhotoEditRecipe.Original to Color.GREEN)
        draft.mediaAttachments.zip(expectedPhotos).forEach { (attachment, expected) ->
            val session =
                checkNotNull(app.editorSessionStore.committed(account, group, attachment.id, attachment.editorDigest()))
            assertEquals(expected.first, session.recipe)
            val original = checkNotNull(app.editorSourceStore.bytes(session.sourceLeaseId))
            assertArrayEquals(photoBytes(expected.second), original)
            val preview = checkNotNull(renderer.decodePreview(original))
            preview.recycle()
        }
    }

    /** Reads the engine directly so the probe cannot schedule Android cleanup before the force-stop. */
    private suspend fun WhiteNoiseAppState.nativeAccounts(): Set<String> =
        marmotIo {
            listAccounts().map { it.label }.toSet()
        }

    /** Captures actual payload filenames without relying on what the lease index can still find. */
    private fun WhiteNoiseApplication.sourceFiles(): Set<String> =
        noBackupFilesDir
            .resolve(EDITOR_SOURCE_DIRECTORY)
            .listFiles()
            .orEmpty()
            .filter { it.isFile }
            .map { it.name }
            .toSet()

    /** Makes small, distinct rectangular sources so the rotation is also visible in the composer. */
    private fun photoBytes(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Rejects ordinary and retained installs before either fixture touches app state. */
    private fun disposableApplication(): WhiteNoiseApplication {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.ipf.whitenoise.android.preview.pr900000")
        return context.applicationContext as WhiteNoiseApplication
    }

    private data class FixtureDraft(
        val account: String,
        val group: String,
        val leases: Set<String>,
    )

    private companion object {
        const val RECEIPT = "account-wipe-photo-recovery-fixture"
        const val PREPARE_TIMEOUT_MS = 180_000L
        const val RECOVERY_TIMEOUT_MS = 60_000L
        val ROTATED = PhotoEditRecipe(quarterTurnsClockwise = 1)
    }
}
