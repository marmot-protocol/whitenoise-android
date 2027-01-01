package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileTransferProgressFfi
import dev.ipf.whitenoise.android.ui.conversation.media.ringFraction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileUploadProgressTest {
    /** A known zero is an empty ring. The uploaded total includes MDK's tag even when the source was smaller. */
    @Test
    fun ringFollowsEachPhaseAndAttempt() {
        val snapshot = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 116uL, 116uL, 1u)
        val first = snapshot.toUploadProgress()
        snapshot.attempt = 2u
        snapshot.phaseBytes = 0uL
        assertEquals(1f, first.ringFraction)
        assertEquals(0f, snapshot.toUploadProgress().ringFraction)
        snapshot.phaseBytes = 58uL
        assertEquals(0.5f, snapshot.toUploadProgress().ringFraction)
        snapshot.phase = FileUploadPhase.MIRRORING
        snapshot.phaseBytes = 29uL
        assertEquals(0.25f, snapshot.toUploadProgress().ringFraction)
    }

    /** Progress is indeterminate during a pause and until MDK knows the phase total. */
    @Test
    fun noCountMeansNoFraction() {
        FileUploadPhase.entries.forEach { phase ->
            assertNull(FileUploadProgress(phase, 0L, 0L, 0u).ringFraction)
        }
        assertNull(FileUploadProgress(FileUploadPhase.RETRYING, 0L, 100L, 1u).ringFraction)
        assertNull(FileUploadProgress(FileUploadPhase.FINISHING, 0L, 100L, 0u).ringFraction)
    }
}
