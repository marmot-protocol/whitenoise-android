package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.DocumentReadFailure
import org.json.JSONObject
import java.io.File

/** Sources for the loopback send fixture, with distinct bytes so quality levels cannot share a prior upload. */
internal object OutgoingPhotoFixture {
    /** One picked image and the format the sender must actually publish. */
    data class Pick(
        val file: File,
        val quality: MediaQuality,
        val label: String,
        val extension: String,
    )

    /** Generates all four quality inputs and a GIF that must stay a GIF on the compressed path. */
    fun picks(directory: File): List<Pick> =
        MediaQuality.entries.mapIndexed { index, quality ->
            val png = File(directory, "PXL_20261205_14302$index.png")
            writePng(png, index)
            val extension = if (quality.preservesOriginalImageBytes) "png" else "jpg"
            Pick(png, quality, quality.preferenceValue, extension)
        } + gif(directory)

    /** Records observed recipient bytes and asserts the actual published name is neutral. */
    fun receipt(
        pick: Pick,
        fileName: String?,
        bytes: Long,
    ): JSONObject {
        val pattern = Regex("image_[0-9a-f-]{36}\\.${pick.extension}")
        check(fileName != null && fileName.matches(pattern)) { "${pick.label} photo did not use a private name" }
        return JSONObject()
            .put("phase", "outgoing-photo-name")
            .put("route", pick.label)
            .put("received_bytes", bytes)
            .put("private_name", true)
    }

    /** Real HEIC from a generic Files provider must become an image or receive the image refusal. */
    suspend fun verifyGenericHeic(
        sender: ConversationMediaSender,
        testPackage: String,
    ) {
        val source =
            GeneratedVideoDocuments.uri(
                testPackage,
                GeneratedVideoDocuments.HEIC_SOURCE,
                OCTET_STREAM,
                "camera-export.bin",
                0L,
                false,
            )
        val result =
            sender.prepareStagedAttachments(
                imageSlots = emptyList(),
                documentUris = listOf(source),
                preparedImageAttachments = emptyMap(),
                preparedDocumentAttachments = emptyMap(),
                allowFileBacked = true,
                staging = FileBackedSendStaging(),
            )
        val documents = result.documents
        val attachment = documents.attachments.singleOrNull()
        if (attachment == null) {
            check(documents.failures == setOf(DocumentReadFailure.UNPROCESSABLE_IMAGE)) { "Unexpected HEIC refusal" }
        } else {
            check(MediaPipeline.sniffImageMediaType(attachment.plaintextBytes) == MediaPipeline.RECOMPRESSED_MIME)
            check(attachment.fileName.matches(Regex("image_[0-9a-f-]{36}\\.jpg")))
        }
    }

    /** Writes real PNG bytes so the emulator drives the platform codec on the normal send path. */
    private fun writePng(
        file: File,
        index: Int,
    ) {
        val image = Bitmap.createBitmap(PHOTO_EDGE, PHOTO_EDGE, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(Color.rgb(COLOR_STEP * index, COLOR_STEP, COLOR_MID))
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    /** A GIF travels via the original-format branch even with Standard selected. */
    private fun gif(directory: File): Pick {
        val file = File(directory, "PXL_20261205_143029.gif")
        file.writeBytes(Base64.decode(GIF, Base64.DEFAULT))
        return Pick(file, MediaQuality.Standard, "gif", "gif")
    }

    private const val PHOTO_EDGE = 32
    private const val COLOR_STEP = 40
    private const val COLOR_MID = 90
    private const val GIF = "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"
}
