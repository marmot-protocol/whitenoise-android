package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner.stripCommentsAndStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keep display progress on the current attempt. The start watchdog still uses processedBytes separately. */
class FileUploadProgressCoverageTest {
    /** Guard both ends of the path whose behavior is exercised with real retained uploads. */
    @Test
    fun composerPublishesNativeAttemptsWithoutAHighWaterMark() {
        val poller = progressBody("FileBackedComposerUpload")
        val holder = progressBody("RetainedMediaUpload")
        assertTrue("poll the structured snapshot", readsAttempt(poller))
        assertTrue("publish without a high-water mark", publishesAttempt(holder))
    }

    /** A stale path cannot pass by reading the snapshot too or by mentioning the expected call in a comment. */
    @Test
    fun rejectsMixedCountersAndClampedSnapshots() {
        assertFalse(readsAttempt("// onProgress(control.progress())"))
        assertFalse(readsAttempt("onProgress(control.progress())\ncontrol.processedBytes()"))
        assertFalse(publishesAttempt("if (next.fraction < old.fraction) old else snapshot.toUploadProgress()"))
        assertFalse(publishesAttempt("if (snapshot.phaseBytes > previous) snapshot.toUploadProgress()"))
    }

    /** Require the poller to pass through the structured reading and never read the cumulative counter. */
    private fun readsAttempt(body: String): Boolean {
        val code = stripCommentsAndStrings(body).filterNot(Char::isWhitespace)
        return "onProgress(control.progress())" in code && "processedBytes" !in code
    }

    /** Neither the previous byte count nor the previous fraction decides which reading to publish. */
    private fun publishesAttempt(body: String): Boolean {
        val code = stripCommentsAndStrings(body).filterNot(Char::isWhitespace)
        return "snapshot.toUploadProgress()" in code && "fraction" !in code && "phaseBytes" !in code
    }

    /** Limit each assertion to the real reporter and fail if it goes missing. */
    private fun progressBody(file: String): String {
        val source = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$file.kt")
        return source.functionBody("reportTransferProgress")
    }
}
