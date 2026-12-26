package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate: a reply never names a client token. MDK writes any non-empty reply target into the `e` and `q`
 * tags, while the user's own message keeps its send's client token until MDK accepts it. Every hop from the composer
 * to an MDK call that carries a reply target is pinned here. The text, retry, poll and sticker entries are owned by
 * `ReplyTargetForSendTest`, `ReplyTaggedSendsTest` and `ConversationSendRetryIntegrationTest`; the media retry copy
 * and the detached dictation send have no behavior test yet, so they stay pinned here.
 */
class ReplyTargetPublicationCoverageTest {
    /** Each hop toward an MDK call that carries a reply target is called only from its pinned function. */
    @Test
    fun replyCarryingCallsStayOnTheirPinnedPaths() {
        val root = appModuleFile("src/main/java")
        val calls =
            root
                .walkTopDown()
                .filter { it.extension == "kt" }
                .flatMap { file ->
                    val path = file.relativeTo(root).invariantSeparatorsPath.removePrefix(PACKAGE_PATH)
                    replyCalls(file.readText()).map { (call, caller) -> "$call <- $path#$caller" }
                }.sorted()
                .toList()
        assertEquals(PINNED_CALLS.sorted(), calls)
    }

    /** A media reply resolves its target first; only the resolved one is shown, staged as a draft or kept for retry. */
    @Test
    fun mediaRepliesResolveTheirTarget() {
        val queue = appModuleSource(CONTROLLER).functionBody("queueAttachments")
        val resolution = "val target = replyTargetForSend(replyTarget)"
        val resolved = queue.indexOf(resolution)
        assertTrue("queueAttachments must resolve the reply target", resolved >= 0)
        val afterResolution = queue.substring(resolved + resolution.length).replace("replyTarget = target", "")
        assertFalse("the unresolved target is never read after resolution", "replyTarget" in afterResolution)
    }

    /** Detached dictation carries a reply only after verifying it is a publishable event id. */
    @Test
    fun detachedDictationVerifiesReplyTargetBeforeSending() {
        val detached = appModuleSource(DRAFT_SEND).functionBody("sendDetachedDictationText")
        val check = detached.indexOf("isPublishableReplyTarget(replyTarget)")
        val send = detached.indexOf("admitDetachedDictationText(")
        assertTrue("sendDetachedDictationText must verify replyTarget before sending", check in 0 until send)
    }

    /** Names each reply-carrying call in [source] with its enclosing function, skipping declarations and comments. */
    private fun replyCalls(source: String): Sequence<Pair<String, String>> =
        CALL.findAll(source).mapNotNull { match ->
            val start = match.range.first
            val linePrefix = source.substring(source.lastIndexOf('\n', start) + 1, start).trimStart()
            val comment = linePrefix.startsWith("*") || linePrefix.startsWith("//")
            val before = source.substring(maxOf(0, start - DECLARATION_WINDOW), start)
            if (comment || DECLARATION_TAIL.containsMatchIn(before)) return@mapNotNull null
            val caller =
                FUNCTION
                    .findAll(source.substring(0, start))
                    .lastOrNull()
                    ?.groupValues
                    ?.get(1) ?: "<top level>"
            match.groupValues[1] to caller
        }

    private companion object {
        const val PACKAGE_PATH = "dev/ipf/whitenoise/android/"
        const val CONTROLLER = "src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt"
        const val DRAFT_SEND = "src/main/java/dev/ipf/whitenoise/android/state/DraftSend.kt"
        const val DECLARATION_WINDOW = 64

        /** MDK calls that carry a reply target, and the host hops that hand one down to them. */
        val REPLY_CALLS =
            listOf(
                "createTaggedPoll",
                "prepareQueuedMediaReply",
                "publishAdmittedComposerText",
                "publishComposerTextOnce",
                "publishDurableComposerText",
                "publishTaggedComposerText",
                "publishTextWithRetry",
                "replyToMessage",
                "replyToMessageWithClientToken",
                "sendComposerText",
                "sendComposerTextWithToken",
                "sendPreparedMediaReplyWithClientToken",
                "sendTaggedSticker",
                "sendTextWithCustomEmoji",
                "stageMediaReply",
                "submitTaggedMedia",
                "submitTaggedPoll",
                "submitTaggedSticker",
            )

        /** The App Review demo replies only to delivered messages, so its target is always an event id. */
        val PINNED_CALLS =
            listOf(
                "prepareQueuedMediaReply <- state/MediaReplyDraft.kt#admitMediaSource",
                "publishAdmittedComposerText <- state/ConversationControllerSend.kt#publishTextWithRetry",
                "publishComposerTextOnce <- state/ConversationControllerTextSend.kt#publishAdmittedComposerText",
                "publishDurableComposerText <- state/ConversationControllerSend.kt#publishComposerTextOnce",
                "publishTaggedComposerText <- state/ConversationControllerSend.kt#publishComposerTextOnce",
                "publishTextWithRetry <- state/ConversationController.kt#retryFailedSend",
                "publishTextWithRetry <- state/ConversationController.kt#send",
                "replyToMessage <- state/DraftSend.kt#sendComposerText",
                "replyToMessageWithClientToken <- state/DurableLocalSends.kt#sendComposerTextWithToken",
                "sendComposerTextWithToken <- state/AppReviewDemoNative.kt#submitMessage",
                "sendComposerTextWithToken <- state/DetachedDictationAdmission.kt#admitDetachedDictationText",
                "sendComposerTextWithToken <- state/DurableLocalSends.kt#publishDurableComposerText",
                "sendPreparedMediaReplyWithClientToken <- state/DraftFilesUpload.kt#publishRetainedMedia",
                "sendTextWithCustomEmoji <- state/TaggedComposerDraftAdmission.kt#publishTaggedComposerText",
                "stageMediaReply <- state/MediaReplyDraft.kt#prepareQueuedMediaReply",
                "submitTaggedMedia <- state/CustomEmojiSending.kt#sendTextWithCustomEmoji",
                "submitTaggedPoll <- state/PollConversationActions.kt#startPoll",
                "submitTaggedSticker <- state/StickerConversationActions.kt#sendSticker",
            )
        val CALL = Regex("""(?<!\w)(${REPLY_CALLS.joinToString("|")})\s*\(""")
        val DECLARATION_TAIL = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w<>?,*. ]+\.)?$""")
        val FUNCTION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w<>?,*. ]+\.)?(\w+)\s*\(""")
    }
}
