package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot

private val restoreFixtureBytes = "draft fixture".encodeToByteArray()

internal fun nativeAttachment(
    id: String,
    name: String,
    mediaType: String,
    bytes: ByteArray = restoreFixtureBytes.copyOf(),
): MessageDraftAttachmentFfi =
    MessageDraftAttachmentFfi(
        id,
        name,
        mediaType,
        bytes,
        null,
        null,
        null,
        emptyList(),
    )

/** Native-id slots model an already restored saveable shelf without relying on FileProvider shadows. */
internal fun savedNativeSlots(attachments: List<MessageDraftAttachmentFfi>): List<PendingMediaSlot> =
    attachments.map { PendingMediaSlot(it.id, Uri.parse("content://native.saved/${it.id}")) }

/** Keeps editor bookkeeping isolated from the Android key store. */
internal object EmptyRestoreEditorStrings : EditorStringStore {
    override fun readAll(): Map<String, String> = emptyMap()

    override fun replaceAll(values: Map<String, String>) = true

    override fun clear() = Unit
}

/** Keeps unrelated text draft storage entirely in memory. */
private object EmptyRestoreDraftPersistence : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** Hosts disposable drafts without opening a native runtime. */
internal fun createDraftRestoreTestApp(
    context: Context,
    repository: MessageDraftRepository,
    accountRef: String = "account",
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(EmptyRestoreDraftPersistence),
        accountIdHexResolver = { null },
        accounts = emptyList(),
        activeAccountRef = accountRef,
        marmotRuntimeFactory = { error("Draft fixture must stay in memory") },
        messageDraftRepository = repository,
    )

/** Returns the captured native snapshot after a shelf action, then accepts exact draft cleanup. */
internal class DraftRestoreRemovalGateway(
    @Volatile var current: MessageDraftFfi?,
) : MessageDraftGateway {
    var beforeReadReturns: (() -> Unit)? = null
    var beforeSave: (() -> Unit)? = null
    var readFailure: RuntimeException? = null
    var writeFailure: RuntimeException? = null

    /** Delivers one controlled stale read without replaying the removal callback during cleanup. */
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        readFailure?.let { throw it }
        val snapshot = current?.takeIf { it.groupIdHex == groupIdHex }
        val action = beforeReadReturns
        beforeReadReturns = null
        action?.invoke()
        return snapshot
    }

    /** Preserves other native draft fields when only one attachment is removed. */
    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi {
        beforeSave?.invoke()
        writeFailure?.let { throw it }
        return MessageDraftFfi(groupIdHex, content, replyToMessageIdHex, mediaAttachments, 1L, 1L)
            .also { current = it }
    }

    /** Removes the empty native draft after its last attachment is explicitly discarded. */
    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        writeFailure?.let { throw it }
        if (current?.groupIdHex == groupIdHex) current = null
    }

    /** No chat-list background work is part of this restoration fixture. */
    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}
