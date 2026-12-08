package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #4900: no composer media upload holds the chat's group commit lock across its network transfer,
 * and every file transfer is bounded until MDK starts it. `ComposerUploadCommitLockTest` drives the in-memory path
 * through the controller; the file paths need a native transfer control the JVM cannot build, so this gate proves
 * they take the same route.
 */
class ComposerUploadCommitLockCoverageTest {
    /**
     * Each composer upload enters the shared funnel before its native transfer. The file uploads take no commit lock
     * at all, not even to keep a failed send's files; the in-memory send takes it only to admit, after its upload.
     */
    @Test
    fun everyComposerUploadRunsOutsideTheCommitLock() {
        UPLOADS.forEach { upload ->
            val body = appModuleSource(upload.path).functionBody(upload.function)
            val transfer = body.indexOf("${upload.nativeCall}(")
            val calls = FUNNELS.map { name -> body.indexOf("$name(") }
            val funnel = calls.filter { it >= 0 }.minOrNull()
            val lock = body.indexOf("withGroupCommitLock(")
            assertTrue("${upload.function} no longer calls ${upload.nativeCall}", transfer >= 0)
            assertTrue("${upload.function} must upload through the funnel", funnel != null && funnel < transfer)
            if (upload.fileTransfer) {
                assertTrue("${upload.function} must not take the commit lock", lock < 0)
            } else {
                assertTrue("${upload.function} takes the commit lock before its upload", lock < 0 || lock > transfer)
            }
        }
    }

    /**
     * The composer upload wrappers, and the native upload calls they make, have no other caller that could hold the
     * lock around them. Forwards upload through MDK's upload-only calls, which this does not cover.
     */
    @Test
    fun nativeComposerUploadsHaveNoOtherCaller() {
        val lines =
            appModuleFile(MAIN_SOURCES)
                .walkTopDown()
                .filter { it.extension == "kt" }
                .flatMap { file -> file.readLines().map { line -> file.name to line } }
                .filter { (_, line) -> "fun " !in line }
                .toList()
        val wrappers = lines.filter { (_, line) -> UPLOADS.any { line.calls(it.nativeCall) } }
        assertEquals("one call site per composer upload: $wrappers", UPLOADS.size, wrappers.size)
        NATIVE_UPLOADS.forEach { (call, owner) ->
            val callers = lines.filter { (_, line) -> line.calls(call) }.map { it.first }
            assertEquals("$call must be called once, from $owner", listOf(owner), callers)
        }
    }

    /** Whether this line calls [function] by name, as `name(` with no identifier character before it. */
    private fun String.calls(function: String): Boolean = Regex("""\b$function\(""").containsMatchIn(this)

    /** The funnel's locked step checks Cancel and ownership only; the upload itself runs after the lock is released. */
    @Test
    fun theFunnelReleasesTheLockBeforeUploading() {
        val body = appModuleSource(FUNNEL_FILE).functionBody("uploadOutsideCommitLock")
        val lockCall = body.indexOf("withGroupCommitLock(")
        assertTrue("the funnel no longer takes the lock for its ownership check", lockCall >= 0)
        val locked = body.kotlinBlockFrom(body.indexOf('{', lockCall), "the funnel's locked step")
        assertTrue("the locked step must check the user's Cancel", "requireOptimisticSendNotCancelled(" in locked)
        assertFalse("the upload must not run under the lock", "upload()" in locked)
        assertTrue("the upload must run after the lock", body.lastIndexOf("upload()") > lockCall + locked.length)
    }

    /**
     * Every file upload call runs inside the bounded transfer, under the start watchdog a forward uses, so a transfer
     * MDK never starts ends.
     */
    @Test
    fun fileTransfersAreBoundedUntilTheyStart() {
        UPLOADS.filter { it.fileTransfer }.forEach { upload ->
            val body = appModuleSource(upload.path).functionBody(upload.function)
            val call = body.indexOf("boundedTransfer {")
            assertTrue("${upload.function} must bound its transfer", call >= 0)
            val bounded = body.kotlinBlockFrom(body.indexOf('{', call), "${upload.function}'s bounded transfer")
            assertTrue("${upload.function} must upload inside the bounded transfer", "${upload.nativeCall}(" in bounded)
        }
        val source = appModuleSource(FUNNEL_FILE)
        val declaration = source.indexOf("fun <T> RetainedMediaUpload.boundedTransfer(")
        assertTrue("boundedTransfer moved; update the gate", declaration >= 0)
        val next = source.indexOf("\n/**", declaration).takeIf { it >= 0 } ?: source.length
        val transfer = source.substring(declaration, next)
        assertTrue("the bounded transfer must use the start watchdog", "withUploadStartWatchdog(" in transfer)
    }

    /** One composer upload site: the function that starts it, and the native transfer it runs. */
    private data class Upload(
        val path: String,
        val function: String,
        val nativeCall: String,
        val fileTransfer: Boolean,
    )

    private companion object {
        const val MAIN_SOURCES = "src/main/java"
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val FUNNEL_FILE = "$STATE/ComposerUploadCommitLock.kt"
        val FUNNELS = listOf("uploadComposerSend", "uploadOutsideCommitLock")
        val NATIVE_UPLOADS =
            listOf(
                "uploadMediaWithClientToken" to "DurableLocalSends.kt",
                "uploadMediaFilesWithClientToken" to "DurableLocalSends.kt",
                "uploadMessageDraftAttachments" to "DraftFilesUpload.kt",
            )
        const val MEDIA = "$STATE/ConversationControllerMedia.kt"
        const val SEND = "$STATE/ConversationControllerSend.kt"
        val UPLOADS =
            listOf(
                Upload(MEDIA, "performMediaUpload", "uploadComposerMediaWithToken", fileTransfer = false),
                Upload(SEND, "uploadFileBackedRetained", "uploadComposerMediaFilesWithToken", fileTransfer = true),
                Upload(SEND, "uploadDraftStoredRetained", "uploadComposerDraftFiles", fileTransfer = true),
                Upload(SEND, "uploadOwnedDraftCopies", "uploadOwnedDraftCopyFiles", fileTransfer = true),
            )
    }
}
