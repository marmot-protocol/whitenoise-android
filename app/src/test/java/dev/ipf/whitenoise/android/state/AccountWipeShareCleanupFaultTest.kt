package dev.ipf.whitenoise.android.state

import android.app.Application
import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.deletePrivateShareFile
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import java.io.File

/**
 * A wiped account's inbound-share cleanup reports each failed delete in the wipe receipt and keeps its record, and
 * never deletes an original another account's shelf or a pending share request still holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountWipeShareCleanupFaultTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val context: Application = RuntimeEnvironment.getApplication()

    /** A lease file that refuses deletion keeps the receipt incomplete until a later attempt removes it. */
    @Test
    fun failedLeaseDeletionPreventsACleanReceipt() =
        runBlocking {
            val root = temporary.newFolder("shares")
            val faulty = shareFiles(root) { it.extension != "lease" }
            val uri = staged(faulty, WIPED_SHARE_ACCOUNT)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertFailed(state.wipeShares(faulty))
            assertEquals(listOf(cleanup), state.accountWipeCleanupJournal().pending())
            assertNull("an unshared original is still deleted", faulty.resolve(uri))
            assertTrue(leases(root).isNotEmpty())

            val healthy = shareFiles(root)
            assertNull(state.wipeShares(healthy))
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
            assertTrue(leases(root).isEmpty())
        }

    /** An original that refuses deletion keeps the receipt incomplete and keeps the lease that names it. */
    @Test
    fun failedOriginalDeletionPreventsACleanReceiptAndKeepsItsLease() =
        runBlocking {
            val root = temporary.newFolder("shares")
            val faulty = shareFiles(root) { it.extension != "bin" }
            val uri = staged(faulty, WIPED_SHARE_ACCOUNT)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertFailed(state.wipeShares(faulty))
            assertEquals(listOf(cleanup), state.accountWipeCleanupJournal().pending())
            assertNotNull(faulty.resolve(uri))
            val id = checkNotNull(uri.lastPathSegment)
            assertTrue("the lease keeps naming the undeleted original", leases(root).any { id in it.readText() })

            val healthy = shareFiles(root)
            assertNull(state.wipeShares(healthy))
            assertNull(healthy.resolve(uri))
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
        }

    /** Metadata that outlived its deleted original is still removed by the retry before the lease and record go. */
    @Test
    fun metadataLeftByAFailedAttemptIsRemovedOnRetry() =
        runBlocking {
            val root = temporary.newFolder("shares")
            val faulty = shareFiles(root) { it.extension != "json" }
            val uri = staged(faulty, WIPED_SHARE_ACCOUNT)
            val metadata = File(root, "${checkNotNull(uri.lastPathSegment)}.json")
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertFailed(state.wipeShares(faulty))
            assertNull("the original is already gone", faulty.resolve(uri))
            assertTrue(metadata.isFile)
            assertEquals(listOf(cleanup), state.accountWipeCleanupJournal().pending())
            assertTrue("the lease keeps naming the share", leases(root).isNotEmpty())

            assertNull(state.wipeShares(shareFiles(root)))
            assertFalse(metadata.exists())
            assertTrue(leases(root).isEmpty())
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
        }

    /** A lease that cannot be read might hold the wiped account's originals, so nothing is deleted until it reads. */
    @Test
    fun unreadableLeaseKeepsTheRecordAndEveryOriginal() =
        runBlocking {
            val root = temporary.newFolder("shares")
            val files = shareFiles(root)
            val uri = staged(files, WIPED_SHARE_ACCOUNT)
            val damaged = File(root, "send-damaged.lease").apply { writeText("{not json") }
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertFailed(state.wipeShares(files))
            assertNotNull(files.resolve(uri))
            assertEquals(listOf(uri), files.leases.loadShelf(WIPED_SHARE_ACCOUNT, GROUP))
            assertEquals(listOf(cleanup), state.accountWipeCleanupJournal().pending())

            assertTrue(damaged.delete())
            assertNull(state.wipeShares(files))
            assertNull(files.resolve(uri))
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
        }

    /** A share directory that exists but cannot be listed is not mistaken for one with no owners. */
    @Test
    fun unlistableShareDirectoryKeepsTheRecord() =
        runBlocking {
            val notADirectory = temporary.newFile("shares")
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertFailed(state.wipeShares(shareFiles(notADirectory)))
            assertEquals(listOf(cleanup), state.accountWipeCleanupJournal().pending())

            assertTrue(notADirectory.delete())
            assertNull("a missing directory holds nothing", state.wipeShares(shareFiles(notADirectory)))
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
        }

    /** Originals another account's shelf or a pending request holds keep their bytes and metadata. */
    @Test
    fun originalsHeldByAnotherOwnerSurviveTheWipe() =
        runBlocking {
            val root = temporary.newFolder("shares")
            val files = shareFiles(root)
            val shelved = staged(files, WIPED_SHARE_ACCOUNT)
            val requested = staged(files, null)
            files.leases.saveShelf(WIPED_SHARE_ACCOUNT, GROUP, listOf(shelved, requested))
            files.leases.saveShelf(SURVIVING_SHARE_ACCOUNT, GROUP, listOf(shelved))
            files.leases.holdRequest("pending-request", listOf(requested))
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            assertNull(state.wipeShares(files))
            assertTrue(files.leases.loadShelf(WIPED_SHARE_ACCOUNT, GROUP).isEmpty())
            assertEquals(listOf(shelved), files.leases.loadShelf(SURVIVING_SHARE_ACCOUNT, GROUP))
            listOf(shelved, requested).forEach { uri ->
                assertNotNull(files.resolve(uri))
                assertNotNull(files.metadata(uri))
            }
            assertTrue(state.accountWipeCleanupJournal().pending().isEmpty())
        }

    private suspend fun WhiteNoiseAppState.wipeShares(files: PrivateShareFiles) =
        wipeDecryptedMediaFromDisk(WIPED, retireSession = false, WIPED_SHARE_ACCOUNT) { files }

    private fun assertFailed(failure: WipeFailureItem?) {
        assertTrue(failure?.reason.orEmpty().contains(context.getString(R.string.wipe_media_cleanup_failed)))
    }

    private fun shareFiles(
        root: File,
        canDelete: (File) -> Boolean = { true },
    ) = PrivateShareFiles(root, "test.private-share", deleteFile = { canDelete(it) && deletePrivateShareFile(it) })

    private fun leases(root: File) = root.listFiles().orEmpty().filter { it.extension == "lease" }

    /** Creates a completed one-byte original, held by [account]'s shelf when one is given. */
    private fun staged(
        files: PrivateShareFiles,
        account: String?,
    ): Uri {
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1))
        files.finish(uri, "file", "application/octet-stream", 1)
        account?.let { files.leases.saveShelf(it, GROUP, listOf(uri)) }
        return uri
    }

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = SURVIVING,
        )

    private companion object {
        const val WIPED = "wiped-account"
        const val SURVIVING = "surviving-account"
        const val WIPED_SHARE_ACCOUNT = "aa00"
        const val SURVIVING_SHARE_ACCOUNT = "bb00"
        const val GROUP = "aa11bb22"
        val cleanup = AccountWipeCleanup(WIPED, WIPED_SHARE_ACCOUNT, removed = true)
    }
}
