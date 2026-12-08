package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import kotlinx.coroutines.CoroutineScope

/** Shared setup and helpers for MessageForwardingTest and MessageForwardOperationOwnerTest. */
internal abstract class MessageForwardingTestBase {
    /** One-target text forward used by the slow-phase tests. */
    protected fun CoroutineScope.textSession(transport: ForwardTransport) =
        ForwardSession(
            scope = this,
            messages = listOf(textPayload("first", "first")),
            targetGroupIds = listOf("target"),
            transport = transport,
        )

    /** One-target single-attachment forward used by the slow-phase tests. */
    protected fun CoroutineScope.mediaSession(transport: ForwardTransport) =
        ForwardSession(
            scope = this,
            messages = listOf(mediaPayload("media", null, "notes.txt")),
            targetGroupIds = listOf("target"),
            transport = transport,
        )

    /** A forward of [messages] to [targets] through [transport], with the production defaults otherwise. */
    protected fun CoroutineScope.forwardSession(
        transport: ForwardTransport,
        vararg messages: ForwardMessagePayload,
        targets: List<String> = listOf("target"),
        preparationTimeoutMillis: Long? = null,
    ): ForwardSession =
        if (preparationTimeoutMillis == null) {
            ForwardSession(scope = this, messages = messages.toList(), targetGroupIds = targets, transport = transport)
        } else {
            ForwardSession(
                scope = this,
                messages = messages.toList(),
                targetGroupIds = targets,
                transport = transport,
                preparationTimeoutMillis = preparationTimeoutMillis,
            )
        }

    protected fun ForwardSession.onlyTarget(): ForwardTargetProgress = state.value.targets.single()

    protected fun textPayload(
        id: String,
        text: String,
    ) = ForwardMessagePayload.Text("source", id, text)

    protected fun mediaPayload(
        id: String,
        caption: String?,
        vararg fileNames: String,
    ) = ForwardMessagePayload.Media(
        sourceGroupIdHex = "source",
        sourceMessageIdHex = id,
        caption = caption,
        attachments =
            fileNames.mapIndexed { index, fileName ->
                ForwardAttachmentSource(index, reference(fileName, "source-$index"))
            },
    )

    /** Builds the APK payload used to verify both liveness and typed metadata preservation. */
    protected fun apkPayload() =
        ForwardMessagePayload.Media(
            sourceGroupIdHex = "source",
            sourceMessageIdHex = "apk-message",
            caption = null,
            attachments =
                listOf(
                    ForwardAttachmentSource(
                        attachmentIndex = 0,
                        reference = reference("white-noise.apk", "apk-source", mediaType = APK_MIME),
                    ),
                ),
        )

    protected companion object {
        fun reference(
            fileName: String,
            hashPrefix: String,
            sourceEpoch: ULong = 7uL,
            mediaType: String = "application/octet-stream",
        ) = forwardTestReference(fileName, hashPrefix, sourceEpoch, mediaType)

        const val APK_MIME = "application/vnd.android.package-archive"
    }
}
