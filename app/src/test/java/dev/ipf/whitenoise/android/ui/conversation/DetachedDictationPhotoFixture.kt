package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope

// What the detached dictation tests (#6524) do with the early photo fixture: leave a chat with saved photos, finish a
// dictation for it with no composer shown, and read what came of it.

/** Whether the fixture has published a message. */
internal val EarlyPhotoFixture.hasPublished get() = events.any { it.startsWith("publish ") }

/** A composer whose [photos] are stored in the draft. */
internal fun EarlyPhotoFixture.preparedComposer(
    scope: TestScope,
    photos: Int,
): ConversationStagedAttachments {
    val composer = composerWith(List(photos) { photo(it) })
    scope.awaitUntil("the photos prepared") { draftRows.size == photos && !composer.mediaDraftState.isPreparing }
    return composer
}

/** Stages [photos], waits until the draft stores them, then closes the composer the way leaving the chat does. */
internal fun EarlyPhotoFixture.leaveWith(
    scope: TestScope,
    photos: Int,
) {
    preparedComposer(scope, photos).mediaDraftState.dispose()
    installClosedChat()
}

/**
 * Gives detached sends a controller like the fixture's own, with no screen, whose uploads and publishes join
 * the fixture's events. [whileOpening] runs when the chat opens, [beforeUpload] after its token is recorded.
 */
internal fun EarlyPhotoFixture.installClosedChat(
    beforeUpload: () -> Unit = {},
    beforePublish: () -> Unit = {},
    onController: (ConversationController) -> Unit = {},
    readGroup: suspend (String, String) -> AppGroupRecordFfi? = { _, _ -> controller.group },
    whileOpening: () -> Unit = {},
) {
    state.detachedStagedSends.reads =
        DetachedChatReads(
            sender = { _, _ ->
                val closed =
                    collectionLifecycleController(
                        state,
                        upload = { request ->
                            val sizes = request.attachments.joinToString { "${it.dim}" }
                            beforeUpload()
                            uploads.withLock { events += "upload $sizes" }
                        },
                        publish = { caption ->
                            beforePublish()
                            events += "publish $caption"
                        },
                    )
                closed.retryMembers()
                onController(closed)
                whileOpening()
                ConversationMediaSender(state, closed, state.appContext, fileBackedLimits = { null }) {}
            },
            group = readGroup,
            reply = { _, _, _ -> null },
        )
}

/**
 * Finishes a dictation of "spoken" for the fixture's chat after any [typed] draft text, with no composer shown.
 * [atHandover] runs when the send claims the dictation, [whenPending] when its pending message is announced. With
 * [translation] the chat translates what it sends, and the request carries that text the way dictation hands it over.
 */
internal fun EarlyPhotoFixture.dictate(
    scope: TestScope,
    typed: String = "",
    translation: String? = null,
    atHandover: () -> Unit = {},
    whenPending: () -> Unit = {},
): Deferred<Boolean> {
    val dictated = dictation(typed, atHandover, whenPending)
    val request = translation?.let(dictated::translated) ?: dictated
    return scope.async { state.sendDictationTranscriptIfOriginUnchanged(request) }
}

/** The request of a dictation of "spoken" for the fixture's chat after any [typed] draft text, see [dictate]. */
internal fun EarlyPhotoFixture.dictation(
    typed: String = "",
    atHandover: () -> Unit = {},
    whenPending: () -> Unit = {},
) = ConversationDictationSendRequest(
    accountRef = account,
    groupIdHex = group,
    expectedDraftRevision = state.composerDraftGeneration(account, group),
    expectedDraftText = typed,
    payload = "$typed spoken".trim(),
    beginDispatch = {
        atHandover()
        events += "handover"
        true
    },
    onDispatchRejectedBeforeTransport = { events += "rejected" },
    onPendingShown = {
        events += "pending"
        whenPending()
    },
)

/** The words the fixture's chat keeps in its draft. */
internal val EarlyPhotoFixture.draftText get() = state.draftStore.get(account, group).orEmpty()

/** Whether a detached send's collection is still followed, until its words are sent, back in the draft or given up. */
internal val EarlyPhotoFixture.followsACollection get() = state.detachedStagedSends.collections.isFollowing

/** Whether the person was told that a dictated message was not sent. */
internal val EarlyPhotoFixture.saidNotSent
    get() = state.transientNotice?.title == AppText.Resource(R.string.dictation_send_blocked)

/**
 * What a test runs when the pending message is announced to lose the journaled collection's last file in its own
 * preparation, before it prepares its first message. [dropped] hears whether the collection was dropped for it.
 */
internal fun EarlyPhotoFixture.losingAFile(
    scope: TestScope,
    dropped: (Boolean) -> Unit,
): () -> Unit =
    {
        val journaled = requireNotNull(operation)
        val lost = setOf(journaled.items.last().id)
        val prepared = PreparedChunk(emptyList(), emptyList(), lost, null, emptyList(), overflow = null)
        // The collection asks this of every message it has prepared.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dropped(state.dropsDetachedCollection(journaled, prepared))
        }
    }
