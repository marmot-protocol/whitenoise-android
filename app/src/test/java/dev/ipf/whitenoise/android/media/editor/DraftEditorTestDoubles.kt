package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import java.io.File

/** No-op [EditorStringStore] for draft tests that do not persist media editor sessions. */
internal object NoOpEditorStringStore : EditorStringStore {
    override fun readAll(): Map<String, String> = emptyMap()

    override fun replaceAll(values: Map<String, String>): Boolean = true

    override fun clear() = Unit
}

/** In-memory [EditorStringStore] with optional read and write fault injection. */
internal class InMemoryEditorStrings(
    var failReads: Boolean = false,
    var failWrites: Boolean = false,
) : EditorStringStore {
    var values = linkedMapOf<String, String>()

    override fun readAll(): Map<String, String>? = if (failReads) null else values.toMap()

    override fun replaceAll(values: Map<String, String>): Boolean {
        if (failWrites) return false
        this.values = LinkedHashMap(values)
        return true
    }

    override fun clear() = values.clear()
}

/** In-memory [EditorEncryptedPayloadStore] returning defensive byte copies. */
internal class InMemoryEditorPayloads : EditorEncryptedPayloadStore {
    val values = linkedMapOf<String, ByteArray>()

    override fun prepare() = Unit

    override fun contains(key: String): Boolean = key in values

    override fun get(key: String): ByteArray? = values[key]?.copyOf()

    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        values[key] = bytes.copyOf()
        return true
    }

    /** Runs failure injection before retiring a test payload. */
    override fun remove(key: String): Boolean {
        values.remove(key)
        return true
    }

    /** Retires every unreferenced test payload and reports any refused deletion. */
    override fun retainOnly(keys: Set<String>): Boolean {
        values.keys.retainAll(keys)
        return true
    }

    override fun clear() = values.clear()
}

/**
 * Single-draft in-memory [MessageDraftGateway] with optional group filtering, lifecycle hooks,
 * and save/delete fault injection.
 */
internal class InMemoryMessageDraftGateway(
    var current: MessageDraftFfi? = null,
    private val matchGroupId: Boolean = false,
) : MessageDraftGateway {
    var saveCalls = 0
    var failSave = false
    var failDelete = false
    var beforeRead: (() -> Unit)? = null
    var beforeSave: (() -> Unit)? = null

    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        beforeRead?.invoke()
        return current?.takeIf { !matchGroupId || it.groupIdHex == groupIdHex }
    }

    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi {
        beforeSave?.invoke()
        if (failSave) error("save failed")
        return MessageDraftFfi(
            groupIdHex = groupIdHex,
            content = content,
            replyToMessageIdHex = replyToMessageIdHex,
            mediaAttachments = mediaAttachments,
            createdAtMs = current?.createdAtMs ?: 1L,
            updatedAtMs = (current?.updatedAtMs ?: 0L) + 1L,
        ).also {
            saveCalls += 1
            current = it
        }
    }

    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        if (failDelete) error("delete failed")
        if (!matchGroupId || current?.groupIdHex == groupIdHex) current = null
    }

    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}

/** The directory new editor sources use under a test [root]. */
internal fun editorSourceDir(root: File): File = File(root, EDITOR_SOURCE_DIRECTORY)

/** The directory editor sources from before #5965 use under a test [root]. */
internal fun legacyEditorSourceDir(root: File): File = File(root, LEGACY_EDITOR_SOURCE_DIRECTORY)
