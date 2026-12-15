package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.media.MediaReferenceSupport

/**
 * NIP-30 custom emoji over Marmot: an `["emoji", code, url]` tag names the message's own encrypted
 * image attachment whose locator is `url`. That attachment is the artwork for `:code:` in the same
 * event, not a file the sender shared.
 */
object Nip30Emoji {
    private const val TAG_NAME = "emoji"
    private const val TAG_SIZE = 3
    private const val TAG_SIZE_WITH_SET = 4
    private val codePattern = Regex("[A-Za-z0-9_-]{1,64}")
    private val shortcodeInText = Regex(":($codePattern):")

    /** MDK's per-event tag row limit. */
    const val MAX_TAGS = 64

    /** MDK's limit on the combined length of every tag value, in UTF-8 bytes. */
    const val MAX_TAG_VALUE_BYTES = 16 * 1024

    /** Whether [tags] carry any emoji tag, so they are the event's own tags rather than a stripped projection. */
    fun hasEmojiTags(tags: List<MessageTagFfi>): Boolean = tags.any { it.values.firstOrNull() == TAG_NAME }

    /**
     * The `:code:`s each image attachment defines, keyed by protocol attachment index and in tag
     * order. Aliases of one image share its attachment, so one attachment may carry several codes.
     * The first well-formed tag for a code wins even when it names no attachment, so a repeated
     * code with another URL cannot rebind it. Every matching image slot is claimed, matching native
     * attachment-history roles; renderers may still choose the first image for each shortcode.
     *
     * Received tags and locators are untrusted and unbounded, so only the first [MAX_TAGS] codes and
     * images are considered, and locators are indexed once instead of rescanned per code. Anything
     * past that budget keeps its text and ordinary attachment fallbacks.
     */
    fun attachmentShortcodes(
        tags: List<MessageTagFfi>,
        attachments: List<IndexedAttachment>,
    ): Map<Int, List<String>> {
        val images =
            attachments
                .asSequence()
                .filter { MediaReferenceSupport.isImageMedia(it.value) }
                .take(MAX_TAGS)
                .toList()
        if (images.isEmpty()) {
            return emptyMap()
        }
        val imagesByLocator = HashMap<String, MutableList<Int>>()
        for ((position, image) in images.withIndex()) {
            for (locator in image.value.locators) {
                val claimants = imagesByLocator.getOrPut(locator.value) { mutableListOf() }
                if (claimants.lastOrNull() != position) {
                    claimants.add(position)
                }
            }
        }
        val defined = linkedMapOf<Int, MutableList<String>>()
        tags
            .asSequence()
            .mapNotNull(::shortcodeAndUrl)
            .distinctBy { (shortcode, _) -> shortcode }
            .take(MAX_TAGS)
            .forEach { (shortcode, url) ->
                imagesByLocator[url]?.forEach { position ->
                    defined.getOrPut(images[position].index) { mutableListOf() }.add(shortcode)
                }
            }
        return defined
    }

    /** Whether [shortcode] (`:code:`) is within the alphabet and length a sent emoji tag may use. */
    fun isSendable(shortcode: String): Boolean = codePattern.matches(shortcode.trim(':'))

    /**
     * Every distinct `:code:` in [text], in first-appearance order. Codes inside inline code spans
     * and fenced blocks are literal text, the same as when rendered, so they never attach artwork.
     */
    fun shortcodesIn(text: String): List<String> {
        val matches = shortcodeInText.findAll(text).toList()
        if (matches.isEmpty()) {
            return emptyList()
        }
        val outsideCode = outsideRanges(rawCodeRanges(text))
        return matches
            .filter { outsideCode(it.range.first, it.range.last + 1) }
            .map { it.value }
            .distinct()
    }

    /** The `["emoji", code, url]` row naming an attachment by its first locator, for a `:code:` shortcode. */
    fun tag(
        shortcode: String,
        url: String,
    ): List<String> = listOf(TAG_NAME, shortcode.trim(':'), url)

    /** `:code:` and url of a well-formed emoji tag. */
    private fun shortcodeAndUrl(tag: MessageTagFfi): Pair<String, String>? {
        val values = tag.values
        if (values.size !in TAG_SIZE..TAG_SIZE_WITH_SET || values[0] != TAG_NAME) {
            return null
        }
        return (":${values[1]}:" to values[2]).takeIf { codePattern.matches(values[1]) && values[2].isNotBlank() }
    }
}

/** An accepted attachment paired with its position among the message's `imeta` tags. */
typealias IndexedAttachment = IndexedValue<MediaAttachmentReferenceFfi>

/** A rejected attachment paired with the `imeta` slot it occupies. */
typealias IndexedRejection = IndexedValue<MediaAttachmentRejectionFfi>

/**
 * Bridges MarmotKit's per-attachment outcomes to the app's reference-based media surfaces.
 *
 * MDK 0.10.0 reports every `imeta` tag of a message as [MediaAttachmentOutcomeFfi.Accepted] or
 * [MediaAttachmentOutcomeFfi.Rejected], in tag order. The `attachmentIndex` counts rejected siblings, so
 * it is the same index `listMedia`, cache keys and download requests use. Callers that render or cache
 * by position must take the indexed forms here rather than re-indexing a compacted reference list.
 */
object MessageAttachments {
    /** Accepted references keyed by their protocol attachment index, rejected slots skipped but not renumbered. */
    fun accepted(outcomes: List<MediaAttachmentOutcomeFfi>): List<IndexedAttachment> =
        outcomes.mapNotNull { outcome ->
            (outcome as? MediaAttachmentOutcomeFfi.Accepted)?.let {
                IndexedValue(it.attachmentIndex.toInt(), it.reference)
            }
        }

    /** Rejected slots in tag order, for placeholders that keep the message's attachment layout truthful. */
    fun rejected(outcomes: List<MediaAttachmentOutcomeFfi>): List<IndexedRejection> =
        outcomes.mapNotNull { outcome ->
            (outcome as? MediaAttachmentOutcomeFfi.Rejected)?.let {
                IndexedValue(it.attachmentIndex.toInt(), it.rejection)
            }
        }

    /** Accepted references only, for consumers that never derive an attachment index from position. */
    fun acceptedReferences(outcomes: List<MediaAttachmentOutcomeFfi>): List<MediaAttachmentReferenceFfi> {
        val accepted = accepted(outcomes)
        return accepted.map { it.value }
    }

    /** Whether any accepted attachment is present. */
    fun hasAccepted(outcomes: List<MediaAttachmentOutcomeFfi>): Boolean {
        val accepted = accepted(outcomes)
        return accepted.isNotEmpty()
    }

    /** Wraps positional references as accepted outcomes, for optimistic rows and fixtures without rejections. */
    fun acceptedOutcomes(references: List<MediaAttachmentReferenceFfi>): List<MediaAttachmentOutcomeFfi> =
        references.mapIndexed { index, reference ->
            MediaAttachmentOutcomeFfi.Accepted(attachmentIndex = index.toUInt(), reference = reference)
        }

    /** Indexes a positional reference list the same way [accepted] indexes outcomes. */
    fun indexed(references: List<MediaAttachmentReferenceFfi>): List<IndexedAttachment> {
        val indexed = references.withIndex()
        return indexed.toList()
    }
}
