package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Visual pick preparation derives recipient-visible names from output format, never provider metadata. */
class OutgoingMediaNameCoverageTest {
    /** Both direct readers and the editor's persistent draft path use the same name allocator. */
    @Test
    fun visualPreparationNamesAttachmentsWithoutTheProviderName() {
        val reader = appModuleSource("$SRC/ui/conversation/ConversationAttachmentReader.kt")
        val pipeline = appModuleSource("$SRC/media/MediaPipeline.kt")
        val stager = appModuleSource("$SRC/media/editor/PhotoDraftStager.kt")
        val editor = appModuleSource("$SRC/media/editor/PhotoEditorCommitter.kt")

        assertPrivateNaming(
            reader,
            "readRawAnimatedImageAttachment",
            "readRecompressedImageAttachment",
            "readFileBackedVideo",
        )
        assertPrivateNaming(pipeline, "prepareOriginalImageInScope", "readVideoForUpload")
        assertPrivateNaming(stager, "stageLease")
        assertPrivateNaming(editor, "commit")
    }

    /** Each named entry point must still exist and keep the privacy boundary at attachment construction. */
    private fun assertPrivateNaming(
        source: String,
        vararg functions: String,
    ) {
        functions.forEach { function ->
            val body = source.functionBody(function)
            assertTrue(function, body.contains("fileName = privateVisualMediaName("))
            assertFalse(function, body.contains("queryDisplayName"))
        }
    }

    private companion object {
        const val SRC = "src/main/java/dev/ipf/whitenoise/android"
    }
}
