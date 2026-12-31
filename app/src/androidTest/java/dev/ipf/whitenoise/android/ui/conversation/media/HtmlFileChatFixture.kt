package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubble
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy

/** An HTML file in the chat, sent by this account or received. */
internal data class HtmlChatFile(
    val html: String,
    val name: String = "page.html",
    val sent: Boolean = true,
)

/**
 * One chat of HTML files, with the app's real controller, encrypted thumbnail store, bubbles and reader. Only
 * MarmotKit is replaced: it answers that it holds every file and refuses anything else. Create it on the main thread.
 */
internal class HtmlFileChatFixture(
    private vararg val files: HtmlChatFile,
) : AutoCloseable {
    private val group = conversationTimelineTestGroup()
    val appState =
        conversationTimelineTestAppState(
            ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
            marmotRuntime = AppMarmotRuntime("html-file-chat", holdsEveryFile()),
        )
    private val records =
        files.mapIndexed { index, file ->
            timelineRecord(messageId(index), (60 + index).toULong(), "").copy(
                direction = if (file.sent) "sent" else "received",
                sender = if (file.sent) ConversationTimelineTestIds.ACCOUNT_ID else SENDER,
                media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, reference(index))),
                sourceEpoch = 1uL,
                recipientConfirmed = true,
            )
        }

    /** The chat that is open. */
    var controller by mutableStateOf(openChat())
        private set

    /** The messages in the order of the given files. */
    val messages: List<TimelineMessage>
        get() {
            val byId = controller.timeline.associateBy { it.record.messageIdHex }
            return files.indices.map { byId.getValue(messageId(it)) }
        }

    init {
        appState.displayThumbnails.clear()
        files.forEachIndexed { index, file -> appState.cacheMediaPlaintext(key(index), file.html.toByteArray()) }
    }

    /** A new opening of the chat with one message for each file. */
    private fun openChat() =
        ConversationController(appState, group, startOnConstruction = false).also {
            runBlocking {
                it.applyTimelinePage(
                    timelinePage(*records.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
        }

    /** Leaves the chat and opens it again. Call on the main thread. */
    fun reopen() {
        controller.onCleared()
        controller = openChat()
    }

    /** True while the encrypted store has a still of file [index]. */
    fun stored(index: Int) = appState.displayThumbnails.shapeOf(key(index)) != null

    /** The test tag of the card of file [index]. */
    fun card(index: Int) = fileAttachmentCardTestTag(messageId(index), 0)

    /** The card identity used by the reader for a capture. */
    fun captureTarget(index: Int): FileCardTarget {
        val file = files[index]
        return FileCardTarget(controller, messageId(index), 0, reference(index), file.sent, SENDER)
    }

    /** The production bubble of file [index]. */
    @Composable
    @Suppress("FunctionNaming")
    fun Bubble(index: Int) =
        key(controller) {
            var menuOpen by remember { mutableStateOf(false) }
            MessageBubble(
                item = messages[index],
                controller = controller,
                appState = appState,
                onOpenConversationMedia = {},
                highlighted = false,
                selectionMode = false,
                textSelectionMode = false,
                onTextSelectionModeChange = {},
                onTextSelectionBoundsChange = {},
                batchSelectable = true,
                selected = false,
                onToggleSelection = {},
                rangeDragActive = false,
                onDragSelectionStart = {},
                onDragSelection = { false },
                onDragSelectionEnd = {},
                onDragSelectionCancel = {},
                quickReactionEmojis = emptyList(),
                recentEmojis = emptyList(),
                onEmojiUsed = {},
                isActionMenuOpen = menuOpen,
                onActionMenuOpenChange = { menuOpen = it },
                onReplyPreviewClick = {},
            )
        }

    /** Call on the main thread. */
    override fun close() {
        controller.onCleared()
        appState.displayThumbnails.clear()
    }

    /** The key under which the app keeps file [index] and its still. */
    private fun key(index: Int): String {
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        return mediaCacheKey(account, group.groupIdHex, messageId(index), 0)
    }

    /** The message that carries file [index]. */
    private fun messageId(index: Int) = "%064x".format(0xc0de00 + index)

    /** An accepted HTML attachment for file [index], whose bytes are already on the device. */
    private fun reference(index: Int) =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "%064x".format(0xa0 + index),
            plaintextSha256 = "%064x".format(0xb0 + index),
            nonceHex = "cc".repeat(12),
            fileName = files[index].name,
            mediaType = "text/html",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )

    private companion object {
        val SENDER = "ab".repeat(32)

        /** Answers the one question the store asks before it keeps a still. */
        fun holdsEveryFile(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "attachmentTransferSnapshot" ->
                        AttachmentTransferSnapshotFfi(
                            (args!![2] as List<*>).filterIsInstance<AttachmentLocalTargetFfi>().map {
                                AttachmentTransferStatusFfi(
                                    it.messageIdHex,
                                    AttachmentTransferStateFfi.READY,
                                    null,
                                    0u,
                                    0u,
                                    null,
                                    null,
                                )
                            },
                        )
                    "toString" -> "HtmlFileChat"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
    }
}
