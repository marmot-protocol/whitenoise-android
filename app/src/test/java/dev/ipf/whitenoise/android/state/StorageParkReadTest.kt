package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections

/** #3289: a surface entered after a storage park reads it once, without demanding, for the reader's download. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StorageParkReadTest {
    private val calls = Collections.synchronizedList(mutableListOf<String>())

    /** A body MDK holds parked for storage reads as parked, from one snapshot and no demand. */
    @Test
    fun aParkedBodyReadsAsParkedWithoutDemandingAnything() =
        runBlocking {
            val state = appState { snapshot(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
            assertTrue(state.nativeAttachmentParkedForStorage(REQUEST))
            assertEquals(listOf("attachmentTransferSnapshot"), calls)
        }

    /** A tile whose body Manage storage removed reads that state once, read-only, to offer Download again. */
    @Test
    fun aRemovedBodyReadsItsStateOnceWithoutDemandingAnything() =
        runBlocking {
            for (phase in listOf(AttachmentTransferStateFfi.REMOVED, AttachmentTransferStateFfi.CLEANED_BY_SETTING)) {
                calls.clear()
                assertEquals(phase, appState { snapshot(phase) }.nativeAttachmentState(REQUEST))
                assertEquals(listOf("attachmentTransferSnapshot"), calls)
            }
            assertEquals(null, appState { error("snapshot unavailable") }.nativeAttachmentState(REQUEST))
        }

    /** Any other phase, such as a finished or failed body, is not a park. */
    @Test
    fun otherPhasesAreNotAPark() =
        runBlocking {
            for (phase in listOf(AttachmentTransferStateFfi.READY, AttachmentTransferStateFfi.FAILED)) {
                assertFalse(phase.name, appState { snapshot(phase) }.nativeAttachmentParkedForStorage(REQUEST))
            }
        }

    /** Without a known native target nothing is read, so an idle tile never pages through attachment history. */
    @Test
    fun anUnresolvedTargetReadsNothing() =
        runBlocking {
            val state = appState { snapshot(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
            assertFalse(state.nativeAttachmentParkedForStorage(REQUEST.copy(sourceMessageIdHex = null)))
            assertTrue(calls.isEmpty())
        }

    /** A read that fails is not a park, so the surface simply offers Download as before. */
    @Test
    fun aFailedReadIsNotAPark() =
        runBlocking {
            val state = appState { error("snapshot unavailable") }
            assertFalse(state.nativeAttachmentParkedForStorage(REQUEST))
        }

    /** A park the reader's own download did not cause, such as an automatic one, is never restored or even read. */
    @Test
    fun anUnrecordedParkIsNeverRestored() =
        runBlocking {
            val state = appState { snapshot(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
            assertFalse(state.readerDownloadParkedForStorage(REQUEST))
            assertTrue("an automatic park reached MDK", calls.isEmpty())
        }

    /** The reader's own parked download is restored while MDK still holds the park, and forgotten once it ends. */
    @Test
    fun aReaderParkIsRestoredWhileHeldAndForgottenOnceItEnds() =
        runBlocking {
            var phase = AttachmentTransferStateFfi.STORAGE_BLOCKED
            val state = appState { snapshot(phase) }
            state.recordReaderParkedDownload(REQUEST.copy(sourceMessageIdHex = null))
            assertTrue(state.readerDownloadParkedForStorage(REQUEST))
            phase = AttachmentTransferStateFfi.READY
            assertFalse(state.readerDownloadParkedForStorage(REQUEST))
            phase = AttachmentTransferStateFfi.STORAGE_BLOCKED
            assertFalse("an ended park was restored later", state.readerDownloadParkedForStorage(REQUEST))
        }

    /** An account boundary drops every recorded reader park, so none outlives the session that made it. */
    @Test
    fun anAccountBoundaryDropsRecordedReaderParks() =
        runBlocking {
            val state = appState { snapshot(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
            state.recordReaderParkedDownload(REQUEST.copy(sourceMessageIdHex = null))
            assertEquals(1, state.readerParkedDownloads.size)

            state.clearCrossAccountCachesForTest()

            assertEquals(0, state.readerParkedDownloads.size)
            assertFalse(state.readerDownloadParkedForStorage(REQUEST))
        }

    /** The record is bounded, so parks the reader never revisits cannot accumulate for the life of the process. */
    @Test
    fun recordedReaderParksAreBounded() {
        val state = appState { snapshot(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
        repeat(1_000) { state.recordReaderParkedDownload(REQUEST.copy(attachmentIndex = it)) }

        assertTrue(state.readerParkedDownloads.size <= 256)
    }

    /** One signed-in account whose runtime answers the snapshot with [answer]; anything else is unexpected. */
    private fun appState(answer: () -> AttachmentTransferSnapshotFfi) =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { it },
            accounts =
                listOf(stateBAccount(ACCOUNT, ACCOUNT)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime =
                AppMarmotRuntime(
                    "test",
                    Proxy.newProxyInstance(
                        MarmotInterface::class.java.classLoader,
                        arrayOf(MarmotInterface::class.java),
                    ) { _, method, _ ->
                        val name = method.name.substringBefore('-')
                        calls += name
                        check(name == "attachmentTransferSnapshot") { "Unexpected native call: $name" }
                        answer()
                    } as MarmotInterface,
                ),
        )

    /** The one-item snapshot MDK returns for a single target. */
    private fun snapshot(state: AttachmentTransferStateFfi) =
        AttachmentTransferSnapshotFfi(listOf(AttachmentTransferStatusFfi(null, state, null, 0u, 0u, null, null)))

    private companion object {
        const val ACCOUNT = "alice"
        val REQUEST = AttachmentTransferRequest(ACCOUNT, "group", "d1".repeat(32), 0, "51".repeat(32))
    }
}
