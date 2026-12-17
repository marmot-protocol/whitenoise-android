package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localAssetFixture
import dev.ipf.whitenoise.android.state.nativeBoundary
import dev.ipf.whitenoise.android.ui.medialibrary.FakeAttachmentVersion
import dev.ipf.whitenoise.android.ui.medialibrary.historyEntry
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import java.util.concurrent.CopyOnWriteArrayList

internal val STORED_PHOTO_GROUP = "ab".repeat(16)
internal val STORED_PHOTO_MESSAGE = "cd".repeat(32)
internal val STORED_PHOTO_SOURCE = "ef".repeat(32)
private const val RETAINED_PHOTO = "retained-photo"

/**
 * MarmotKit as a Manage storage photo row sees it: the retained copy of one photo, readable in chunks, and a chat
 * history holding that photo's message with [thumbhash]. Every native call is recorded, so a test can tell whether
 * the row paged the history, and a call naming any other account, chat, message or slot is recorded in [unexpected]
 * and answered as if nothing were retained. Without [historyAvailable] every history page read fails. [beforeRead]
 * runs on the native call's thread before each chunk is read, so a test can hold the lease open part way.
 */
internal class StoredPhotoNative(
    private val photo: ByteArray,
    private val thumbhash: String? = null,
    private val historyAvailable: Boolean = true,
    private val beforeRead: () -> Unit = {},
) {
    val calls = CopyOnWriteArrayList<String>()
    val unexpected = CopyOnWriteArrayList<String>()

    /** The history reads the row made, in order. */
    fun historyCalls(): List<String> = calls.filter { it.startsWith("attachmentHistory") }

    /** How many history pages the row asked for, one per lookup of the photo's message. */
    fun historyPages(): Int = calls.count { it == "attachmentHistoryPage" }

    /** Puts this boundary behind [state]'s MarmotKit runtime and returns [state]. */
    fun install(state: WhiteNoiseAppState): WhiteNoiseAppState {
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(state, AppMarmotRuntime("stored-photo-test", nativeBoundary(handler = ::answer)))
        return state
    }

    /** Answers one native call; anything a row should never make fails it. */
    private fun answer(
        name: String,
        args: Array<out Any?>,
    ): Any {
        calls += name
        return when (name) {
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "attachmentLocalAssets" -> listOf(localAsset(args))
            "readAttachmentAsset" -> read(args)
            "attachmentHistoryVersion" -> nativeHandleStub(FakeAttachmentVersion::class.java)
            "attachmentHistoryPage" -> {
                expect(name, args[0] == ACCOUNT_REF && args[1] == STORED_PHOTO_GROUP)
                check(historyAvailable) { "history unavailable" }
                val version = nativeHandleStub(FakeAttachmentVersion::class.java)
                AttachmentPageReadFfi.Page(AttachmentPageFfi(listOf(entry()), version, null, false))
            }
            else -> error("Unexpected native call: $name")
        }
    }

    /** The retained photo, offered only for the listing's exact account, chat, display and source ids and slot. */
    private fun localAsset(args: Array<out Any?>): AttachmentLocalAssetFfi {
        val target = AttachmentLocalTargetFfi(STORED_PHOTO_MESSAGE, STORED_PHOTO_SOURCE, 0u)
        val exact = args[0] == ACCOUNT_REF && args[1] == STORED_PHOTO_GROUP && args[2] == listOf(target)
        return if (expect("attachmentLocalAssets", exact)) {
            localAssetFixture(RETAINED_PHOTO, photo.size.toULong())
        } else {
            localAssetFixture(null, 0u)
        }
    }

    /** One chunk of the retained photo, read only through the reference [localAsset] handed out. */
    private fun read(args: Array<out Any?>): AttachmentLocalBytesFfi {
        beforeRead()
        if (!expect("readAttachmentAsset", args[0] == ACCOUNT_REF && args[1] == RETAINED_PHOTO)) {
            return AttachmentLocalBytesFfi(false, byteArrayOf())
        }
        val offset = (args[2] as Long).toInt()
        val limit = args[3] as Int
        return AttachmentLocalBytesFfi(true, photo.copyOfRange(offset, minOf(photo.size, offset + limit)))
    }

    /** Records [name] in [unexpected] unless its arguments were [exact], and returns [exact]. */
    private fun expect(
        name: String,
        exact: Boolean,
    ): Boolean = exact.also { if (!it) unexpected += name }

    /** The photo's message in the chat's history, carrying [thumbhash]. */
    private fun entry() =
        historyEntry(1).let { template ->
            val accepted = template.attachment as MediaAttachmentOutcomeFfi.Accepted
            template.copy(
                messageIdHex = STORED_PHOTO_MESSAGE,
                sourceMessageIdHex = STORED_PHOTO_SOURCE,
                attachment = accepted.copy(reference = accepted.reference.copy(thumbhash = thumbhash)),
            )
        }
}
