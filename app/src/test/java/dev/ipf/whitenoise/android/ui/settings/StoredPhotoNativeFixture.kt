package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.medialibrary.historyEntry
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

internal val STORED_PHOTO_GROUP = "ab".repeat(16)
internal val STORED_PHOTO_MESSAGE = "cd".repeat(32)
internal val STORED_PHOTO_SOURCE = "ef".repeat(32)

/**
 * MarmotKit as a Manage storage photo row sees it: the retained copy of one photo, readable in chunks, and a chat
 * history holding that photo's message with [thumbhash]. Every native call is recorded, so a test can tell whether
 * the row paged the history.
 */
internal class StoredPhotoNative(
    private val photo: ByteArray,
    private val thumbhash: String? = null,
) {
    val calls = CopyOnWriteArrayList<String>()

    /** The history reads the row made, in order. */
    fun historyCalls(): List<String> = calls.filter { it.startsWith("attachmentHistory") }

    /** Puts this boundary behind [state]'s MarmotKit runtime and returns [state]. */
    fun install(state: WhiteNoiseAppState): WhiteNoiseAppState {
        val boundary =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                _,
                method,
                args,
                ->
                answer(method.name.substringBefore('-'), args)
            } as MarmotInterface
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(state, AppMarmotRuntime("stored-photo-test", boundary))
        return state
    }

    /** Answers one native call; anything a row should never make fails it. */
    private fun answer(
        name: String,
        args: Array<out Any?>?,
    ): Any {
        calls += name
        return when (name) {
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "attachmentLocalAssets" -> listOf(AttachmentLocalAssetFfi("retained-photo", photo.size.toULong()))
            "readAttachmentAsset" -> {
                val offset = (args!![2] as Long).toInt()
                val limit = args[3] as Int
                AttachmentLocalBytesFfi(true, photo.copyOfRange(offset, minOf(photo.size, offset + limit)))
            }
            "attachmentHistoryVersion" -> nativeStub(UnchangedVersion::class.java)
            "attachmentHistoryPage" ->
                AttachmentPageReadFfi.Page(
                    AttachmentPageFfi(listOf(entry()), nativeStub(UnchangedVersion::class.java), null, false),
                )
            else -> error("Unexpected native call: $name")
        }
    }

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

    /** A history that never changes between reads and holds no native handle. */
    private class UnchangedVersion : AttachmentHistoryVersion(NoPointer) {
        /** The fixture's history is fixed, so every read sees the baseline. */
        override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

        /** Nothing native to release. */
        override fun close() = Unit
    }
}

/** Allocates a generated handle without its JNI cleaner, as the other binding fixtures do. */
@Suppress("UNCHECKED_CAST")
private fun <T> nativeStub(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type) as T
}
