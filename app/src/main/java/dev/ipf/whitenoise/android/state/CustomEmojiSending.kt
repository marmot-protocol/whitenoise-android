package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.core.Nip30Emoji
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Refuses a send that MDK would reject for its tag rows, before any image is uploaded. The row
 * count is one emoji tag per shortcode. The byte limit is checked again once the URLs are known.
 */
internal fun precheckEmojiSend(artwork: List<LocalEmojiArtwork>) {
    val limitFailure =
        when {
            artwork.size > Nip30Emoji.MAX_TAGS ->
                "too many custom emoji: ${artwork.size} of ${Nip30Emoji.MAX_TAGS}"
            artwork.sumOf { it.bytes.size.toULong() } > EMOJI_SEND_MAX_BYTES ->
                "too much custom emoji artwork for one message"
            artwork.any { !Nip30Emoji.isSendable(it.shortcode) } ->
                "shortcode cannot be sent as an emoji tag"
            else -> null
        }
    if (limitFailure != null) throw EmojiSendLimitException(limitFailure)
}

/** Refuses tag rows whose combined values exceed MDK's byte limit, before they are sent. */
internal fun checkEmojiTagBytes(tags: List<List<String>>) {
    val bytes = tags.sumOf { row -> row.sumOf { it.toByteArray(Charsets.UTF_8).size } }
    if (bytes > Nip30Emoji.MAX_TAG_VALUE_BYTES) {
        throw EmojiSendLimitException("emoji tag values are $bytes bytes of ${Nip30Emoji.MAX_TAG_VALUE_BYTES}")
    }
}

private const val REACTION_CONTENT_MAX_CHARS = 64

private data class EmojiUploadKey(
    val account: String,
    val group: String,
    val plaintextSha256: String,
    val epoch: ULong,
)

/**
 * Uploaded emoji references, reused while the group's epoch is the one they were encrypted under.
 * One lock per (account, group) serializes that chat's uploads, so a retry or a concurrent send
 * waits for the in-flight upload and then reuses it instead of uploading the same image twice,
 * while other chats upload independently. Only references live here, never plaintext, and a
 * rejected reference is dropped with [invalidate].
 */
internal class EmojiUploadCache {
    private val locks = HashMap<Pair<String, String>, ChatLock>()
    private val references = LinkedHashMap<EmojiUploadKey, MediaAttachmentReferenceFfi>()

    /** A chat's mutex and how many callers hold or wait on it, so the entry leaves [locks] with its last user. */
    private class ChatLock {
        val mutex = Mutex()
        var users = 0
    }

    /** Runs [block] under the lock serializing uploads for one chat, dropping the lock once no caller uses it. */
    private suspend fun <T> withChatLock(
        account: String,
        group: String,
        block: suspend () -> T,
    ): T {
        val key = account to group
        val lock = synchronized(locks) { locks.getOrPut(key) { ChatLock() }.also { it.users++ } }
        try {
            return lock.mutex.withLock { block() }
        } finally {
            synchronized(locks) { if (--lock.users == 0) locks.remove(key) }
        }
    }

    /** How many chats currently hold or await an upload lock; zero when idle. */
    internal val lockCount: Int get() = synchronized(locks) { locks.size }

    /**
     * One reference per distinct image in [artwork], uploading only those not already cached. The
     * cached references are captured under the same monitor that finds the missing ones, so another
     * chat evicting them while this upload runs cannot fail a valid send. The result is assembled from
     * that snapshot plus the fresh uploads, and only then is the shared cache touched and trimmed.
     */
    @Suppress("LongParameterList") // Upload seam separates Blossom transfers onto marmotTransfer from local admission.
    suspend fun referencesFor(
        engine: MarmotInterface,
        account: String,
        group: String,
        artwork: List<LocalEmojiArtwork>,
        currentEpoch: suspend () -> ULong,
        uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi> = {
            engine.uploadEmojiArtwork(account, group, it)
        },
    ): Map<String, MediaAttachmentReferenceFfi> =
        withChatLock(account, group) {
            val epoch = currentEpoch()

            /** The cache key of the image with digest [sha] under the epoch this send was prepared in. */
            fun key(sha: String) = EmojiUploadKey(account, group, sha, epoch)
            val distinct = artwork.distinctBy { it.sha256 }
            val cached = HashMap<String, MediaAttachmentReferenceFfi>()
            val missing =
                synchronized(references) {
                    distinct.filter { emoji ->
                        val hit = references[key(emoji.sha256)]
                        if (hit != null) cached[emoji.sha256] = hit
                        hit == null
                    }
                }
            val uploaded = if (missing.isEmpty()) emptyList() else uploadArtwork(missing)
            val fresh = missing.zip(uploaded) { emoji, reference -> emoji.sha256 to reference }.toMap()
            // Build the result first from the snapshot, so no eviction can remove a reference this send needs.
            val result = artwork.associate { it.sha256 to (fresh[it.sha256] ?: cached.getValue(it.sha256)) }
            synchronized(references) {
                // Touch the batch so it is the newest, then drop the oldest entries beyond the limit.
                result.forEach { (sha, reference) ->
                    references.remove(key(sha))
                    references[key(sha)] = reference
                }
                while (references.size > MAX_ENTRIES) references.remove(references.keys.first())
            }
            result
        }

    /** Forgets every reference for [account] and [group], so the next send re-encrypts under the current epoch. */
    suspend fun invalidate(
        account: String,
        group: String,
    ) {
        withChatLock(account, group) {
            synchronized(references) { references.keys.removeAll { it.account == account && it.group == group } }
        }
    }

    private companion object {
        const val MAX_ENTRIES = 64
    }
}

/**
 * Encrypts and uploads [artwork] without sending anything, returning one reference per image in
 * order. Upload-only (`send = false`), so the references can be named by the message tags that
 * MDK validates when it publishes them.
 */
internal suspend fun MarmotInterface.uploadEmojiArtwork(
    account: String,
    group: String,
    artwork: List<LocalEmojiArtwork>,
): List<MediaAttachmentReferenceFfi> {
    val request =
        MediaUploadRequestFfi(
            attachments =
                artwork.map {
                    MediaUploadAttachmentRequestFfi(it.fileName, it.mediaType, it.bytes, it.dim, it.thumbhash)
                },
            caption = null,
            send = false,
            blossomServer = null,
        )
    val references = uploadMedia(account, group, request).attachments.map { it.reference }
    check(references.size == artwork.size) { "emoji upload returned ${references.size} of ${artwork.size} images" }
    return references
}

/**
 * `["emoji", code, url]` rows naming each emoji by the first locator of its image, in text order.
 * Aliases of one image share a reference, so [referenceBySha] is keyed by image digest.
 */
internal fun emojiTags(
    artwork: List<LocalEmojiArtwork>,
    referenceBySha: Map<String, MediaAttachmentReferenceFfi>,
): List<List<String>> =
    artwork.map { emoji ->
        val url =
            referenceBySha
                .getValue(emoji.sha256)
                .locators
                .first()
                .value
        check(url.isNotBlank()) { "uploaded emoji has no locator" }
        Nip30Emoji.tag(emoji.shortcode, url)
    }

/** Test seam for the emoji send: account, text, emoji, the scope check, then the lock around the publish. */
typealias CustomEmojiSender =
    suspend (String, String, List<LocalEmojiArtwork>, suspend () -> Unit, EmojiPublishLock) -> SendSummaryFfi

/** Runs the given publish while holding whatever lock serializes group commits. */
typealias EmojiPublishLock = suspend (suspend () -> SendSummaryFfi) -> SendSummaryFfi

/**
 * Uploads (or reuses) the images, wrapping any failure as [EmojiUploadFailure] because nothing has
 * been published at that point. Cancellation passes through.
 */
@Suppress("LongParameterList")
private suspend fun MarmotInterface.uploadStage(
    cache: EmojiUploadCache,
    account: String,
    group: String,
    artwork: List<LocalEmojiArtwork>,
    currentEpoch: suspend () -> ULong,
    uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi>,
): Map<String, MediaAttachmentReferenceFfi> =
    try {
        cache.referencesFor(this, account, group, artwork, currentEpoch, uploadArtwork)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Exception,
    ) {
        throw EmojiUploadFailure(failure)
    }

/**
 * One upload-then-publish pass. The upload and tag checks run outside any lock, so a slow upload
 * never blocks cancel or other mutations. Only the publish runs inside [publishLock], after
 * [ensureCurrent] confirms again that the send was not cancelled. A reference MDK rejects drops
 * the cache and surfaces as [EmojiChatChangedException], and any other publish failure
 * propagates unchanged.
 */
@Suppress("LongParameterList")
private suspend fun MarmotInterface.attemptEmojiSend(
    account: String,
    group: String,
    artwork: List<LocalEmojiArtwork>,
    cache: EmojiUploadCache,
    currentEpoch: suspend () -> ULong,
    ensureCurrent: suspend () -> Unit,
    publishLock: EmojiPublishLock,
    uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi>,
    extraTags: List<List<String>>,
    publish: suspend (List<MediaAttachmentReferenceFfi>, List<List<String>>) -> SendSummaryFfi,
): SendSummaryFfi {
    ensureCurrent()
    val referenceBySha = uploadStage(cache, account, group, artwork, currentEpoch, uploadArtwork)
    ensureCurrent()
    val tags = emojiTags(artwork, referenceBySha) + extraTags
    checkEmojiTagBytes(tags)
    val attachments = artwork.map { it.sha256 }.distinct().map { referenceBySha.getValue(it) }
    return try {
        publishLock {
            ensureCurrent()
            publish(attachments, tags)
        }
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Exception,
    ) {
        if (failure is CancellationException || !isStaleMediaReferenceEpoch(failure)) throw failure
        cache.invalidate(account, group)
        throw EmojiChatChangedException(failure)
    }
}

/**
 * Durably admits [text] and its emoji artwork as one tagged media message under [clientToken].
 * A retry checks native ownership before uploading. Limits are checked before any upload. An upload
 * failure is an [EmojiUploadFailure] (nothing published). A reference MDK rejects is re-uploaded
 * once, then reported as [EmojiChatChangedException]. [ensureCurrent] runs after the upload and
 * throws when the account, chat or send was cancelled meanwhile, and runs again inside [publishLock].
 * If the admission response is interrupted, native status resolves any recorded acceptance.
 */
@Suppress("LongParameterList")
internal suspend fun MarmotInterface.sendTextWithCustomEmoji(
    account: String,
    group: String,
    text: String,
    artwork: List<LocalEmojiArtwork>,
    cache: EmojiUploadCache,
    clientToken: String,
    currentEpoch: suspend () -> ULong = { groupMlsState(account, group).epoch },
    ensureCurrent: suspend () -> Unit = {},
    publishLock: EmojiPublishLock = { it() },
    replyTarget: String? = null,
    probeExistingAdmission: Boolean = false,
    uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi> = {
        uploadEmojiArtwork(account, group, it)
    },
): SendSummaryFfi {
    if (probeExistingAdmission) {
        ensureCurrent()
        recoveredLocalSend(account, group, clientToken)?.let { return it }
    }
    return sendCustomEmojiArtwork(
        account,
        group,
        artwork,
        cache,
        currentEpoch,
        ensureCurrent,
        publishLock,
        uploadArtwork = uploadArtwork,
        extraTags = replyTarget?.let { listOf(listOf("e", it), listOf("q", it)) }.orEmpty(),
    ) { attachments, tags ->
        admitLocalSend(account, group, clientToken, probeExistingAdmission = false) {
            submitTaggedMedia(account, group, attachments, text, tags, clientToken)
        }
    }
}

/** Carries one reaction's original artwork and emoji tag through MDK's kind-7 media reaction API. */
@Suppress("LongParameterList")
internal suspend fun MarmotInterface.sendReactionWithCustomEmoji(
    account: String,
    group: String,
    target: String,
    emoji: String,
    artwork: List<LocalEmojiArtwork>,
    cache: EmojiUploadCache,
    currentEpoch: suspend () -> ULong = { groupMlsState(account, group).epoch },
    ensureCurrent: suspend () -> Unit = {},
    publishLock: EmojiPublishLock = { it() },
    uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi> = {
        uploadEmojiArtwork(account, group, it)
    },
): SendSummaryFfi {
    if (emoji.length > REACTION_CONTENT_MAX_CHARS) {
        throw EmojiSendLimitException("reaction content exceeds the native limit")
    }
    return sendCustomEmojiArtwork(
        account,
        group,
        artwork,
        cache,
        currentEpoch,
        ensureCurrent,
        publishLock,
        uploadArtwork = uploadArtwork,
    ) { attachments, tags ->
        reactWithMedia(account, group, target, emoji, tags, attachments)
    }
}

/** Shares upload identity, epoch recovery and publication fencing between messages and reactions. */
@Suppress("LongParameterList")
private suspend fun MarmotInterface.sendCustomEmojiArtwork(
    account: String,
    group: String,
    artwork: List<LocalEmojiArtwork>,
    cache: EmojiUploadCache,
    currentEpoch: suspend () -> ULong,
    ensureCurrent: suspend () -> Unit,
    publishLock: EmojiPublishLock,
    uploadArtwork: suspend (List<LocalEmojiArtwork>) -> List<MediaAttachmentReferenceFfi>,
    extraTags: List<List<String>> = emptyList(),
    publish: suspend (List<MediaAttachmentReferenceFfi>, List<List<String>>) -> SendSummaryFfi,
): SendSummaryFfi {
    precheckEmojiSend(artwork)
    if (artwork.size + extraTags.size > Nip30Emoji.MAX_TAGS) {
        throw EmojiSendLimitException("too many emoji and reply tags")
    }
    checkEmojiTagBytes(extraTags)
    var attempt = 1
    while (true) {
        try {
            return attemptEmojiSend(
                account,
                group,
                artwork,
                cache,
                currentEpoch,
                ensureCurrent,
                publishLock,
                uploadArtwork,
                extraTags,
                publish,
            )
        } catch (stale: EmojiChatChangedException) {
            if (attempt++ >= 2) throw stale
        }
    }
}
