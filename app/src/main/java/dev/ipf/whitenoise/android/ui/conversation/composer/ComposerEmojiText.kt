package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.ui.ConversationEmojiPicker
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.composerEmojiArtwork
import dev.ipf.whitenoise.android.ui.identityEmojiInlineId
import dev.ipf.whitenoise.android.ui.rememberComposerEmojiLibrary
import dev.ipf.whitenoise.android.ui.rememberEmojiArtPainterOrNull
import java.util.Locale

/** Marks the visible slot that draws one shortcode's artwork; the item is the shortcode. */
internal const val COMPOSER_EMOJI_TAG = "composer-emoji"

/**
 * The visible stand-in for a rendered `:shortcode:`: an em-wide space the artwork covers, followed by a word
 * joiner so a line break never separates the artwork from the word after it.
 */
internal const val COMPOSER_EMOJI_SLOT = "\u2003\u2060"

/** The composer's visible text: mention labels and emoji slots, with the stored-to-visible offset mapping. */
internal class ComposerVisualText(
    val mapping: MentionComposer.ChipVisualText,
    val mentionRanges: List<IntRange>,
    val emoji: List<AnnotatedString.Range<String>>,
)

/** One stored run and the visible text that replaces it; [shortcode] is set for body emoji slots. */
private data class VisibleRun(
    val original: IntRange,
    val replacement: String,
    val shortcode: String?,
    val mentionEmojiSlots: List<AnnotatedString.Range<String>> = emptyList(),
)

private val BuiltinComposerEmojiShortcodes: Set<String> by lazy { EmojiShortcodes.builtins.toSet() }

/** Shortcodes the composer sends as emoji: bundled marmots plus the user's sendable, installed and chat sets. */
internal fun composerEmojiShortcodes(library: CustomEmojiSet): Set<String> =
    if (library.composerShortcodes.isEmpty()) {
        BuiltinComposerEmojiShortcodes
    } else {
        BuiltinComposerEmojiShortcodes + library.composerShortcodes
    }

/** Nonliteral occurrences of [shortcodes] in the stored draft, in text order. */
internal fun composerEmojiRanges(
    text: String,
    shortcodes: Set<String>,
): List<AnnotatedString.Range<String>> =
    if (shortcodes.isEmpty() || ':' !in text) {
        emptyList()
    } else {
        EmojiShortcodes.presentationRanges(text).filter { it.item in shortcodes }
    }

/**
 * The shortcodes in [value] that draw as artwork: those in [shortcodes] outside any range the keyboard is composing
 * and with no selection end strictly inside. A caret placed inside a code, or a code being typed, stays editable
 * text, and editing repairs only what is drawn. An edit also leaves alone any code its [incoming] composition
 * touches, so a keyboard that starts composing inside one edits it as text.
 */
internal fun activeComposerEmojiRanges(
    value: TextFieldValue,
    shortcodes: Set<String>,
    incoming: TextRange? = null,
): List<AnnotatedString.Range<String>> {
    val composing = listOfNotNull(value.composition, incoming).filterNot { it.collapsed }
    return composerEmojiRanges(value.text, shortcodes).filter { code ->
        val interior = code.start + 1 until code.end
        val composed = composing.any { code.start < it.max && code.end > it.min }
        !composed && value.selection.start !in interior && value.selection.end !in interior
    }
}

/**
 * Combines [mentions] with one [COMPOSER_EMOJI_SLOT] per range in [emoji], and projects identity-scoped
 * shortcodes inside mention labels when present in [mentionEmojiShortcodes]. The stored draft keeps the
 * canonical `@npub` and `:shortcode:` for sending; only the visible text changes.
 */
internal fun composerVisualText(
    text: String,
    mentions: MentionComposer.ChipVisualText,
    emoji: List<AnnotatedString.Range<String>>,
    mentionEmojiShortcodes: Set<String> = emptySet(),
): ComposerVisualText {
    val labels =
        mentions.ranges.map { range ->
            val rawLabel = mentions.text.substring(range.transformed.first, range.transformed.last + 1)
            projectMentionLabel(range.original, rawLabel, mentionEmojiShortcodes)
        }
    val slots =
        emoji
            .filter { code -> mentions.ranges.none { code.start <= it.original.last && code.end > it.original.first } }
            .map { VisibleRun(it.start until it.end, COMPOSER_EMOJI_SLOT, it.item) }
    val hasMentionEmoji = labels.any { it.mentionEmojiSlots.isNotEmpty() }
    if (slots.isEmpty() && !hasMentionEmoji) {
        return ComposerVisualText(mentions, mentions.ranges.map { it.transformed }, emptyList())
    }
    val visible = StringBuilder()
    val ranges = mutableListOf<MentionComposer.ChipVisualRange>()
    val mentionRanges = mutableListOf<IntRange>()
    val slotRanges = mutableListOf<AnnotatedString.Range<String>>()
    var source = 0
    for (run in (labels + slots).sortedBy { it.original.first }) {
        visible.append(text, source, run.original.first)
        val start = visible.length
        visible.append(run.replacement)
        val transformed = start until visible.length
        ranges += MentionComposer.ChipVisualRange(run.original, transformed)
        if (run.shortcode != null) {
            slotRanges += AnnotatedString.Range(run.shortcode, start, start + 1)
        } else {
            mentionRanges += transformed
            for (slot in run.mentionEmojiSlots) {
                slotRanges += AnnotatedString.Range(slot.item, start + slot.start, start + slot.end)
            }
        }
        source = run.original.last + 1
    }
    visible.append(text, source, text.length)
    return ComposerVisualText(
        MentionComposer.ChipVisualText(visible.toString(), ranges, text.length),
        mentionRanges,
        slotRanges,
    )
}

/** Projects identity-allowed `:shortcode:` spans inside one mention label into single-em composer emoji slots. */
private fun projectMentionLabel(
    original: IntRange,
    rawLabel: String,
    mentionEmojiShortcodes: Set<String>,
): VisibleRun {
    val matches =
        if (mentionEmojiShortcodes.isEmpty() || ':' !in rawLabel) {
            emptyList()
        } else {
            EmojiShortcodes.presentationRanges(rawLabel).filter { it.item in mentionEmojiShortcodes }
        }
    if (matches.isEmpty()) return VisibleRun(original, rawLabel, null)
    val projected = StringBuilder()
    val slots = mutableListOf<AnnotatedString.Range<String>>()
    var cursor = 0
    for (match in matches) {
        projected.append(rawLabel, cursor, match.start)
        val slotStart = projected.length
        projected.append(COMPOSER_EMOJI_SLOT)
        slots += AnnotatedString.Range(identityEmojiInlineId(match.item), slotStart, slotStart + 1)
        cursor = match.end
    }
    projected.append(rawLabel, cursor, rawLabel.length)
    return VisibleRun(original, projected.toString(), null, slots)
}

/** Bundled and device-local emoji artwork for resolved mention chips, isolated from chat/installed sets. */
internal class MentionIdentityEmoji(
    val shortcodes: Set<String>,
    val painters: Map<String, Painter>,
) {
    companion object {
        val Empty = MentionIdentityEmoji(emptySet(), emptyMap())
    }
}

/** Resolves identity-only emoji painters for mention chips currently referenced in [text]. */
@Composable
internal fun rememberMentionIdentityEmoji(
    text: String,
    highlightMentionChips: Boolean,
    mentionCandidates: List<MentionComposer.Candidate>,
): MentionIdentityEmoji {
    val candidatesByNpub =
        remember(mentionCandidates) {
            if (mentionCandidates.isEmpty()) emptyMap() else MentionComposer.candidatesByNpub(mentionCandidates)
        }
    val codes =
        remember(text, highlightMentionChips, candidatesByNpub) {
            if (!highlightMentionChips || '@' !in text || candidatesByNpub.isEmpty()) {
                emptyList()
            } else {
                MentionComposer
                    .chipRanges(text)
                    .mapNotNull { range ->
                        val npub = text.substring(range.first + 1, range.last + 1).lowercase(Locale.ROOT)
                        candidatesByNpub[npub]?.displayName?.takeIf { ':' in it }
                    }.flatMap { name -> EmojiShortcodes.presentationRanges(name).map { it.item } }
                    .distinct()
            }
        }
    if (codes.isEmpty()) return MentionIdentityEmoji.Empty
    val custom = LocalCustomEmoji.current
    val shortcodes = LinkedHashSet<String>(codes.size)
    val painters = LinkedHashMap<String, Painter>(codes.size)
    for (code in codes) {
        key(code) {
            EmojiShortcodes.art(code, custom, emptyMap())?.let { art ->
                rememberEmojiArtPainterOrNull(art)?.let { painter ->
                    shortcodes += code
                    painters[identityEmojiInlineId(code)] = painter
                }
            }
        }
    }
    return if (shortcodes.isEmpty()) MentionIdentityEmoji.Empty else MentionIdentityEmoji(shortcodes, painters)
}

/** The composer's drawn emoji: painters for its field and the codes its edit repair keeps whole. */
internal class ComposerEmoji(
    val painters: Map<String, Painter>,
) {
    /** [repairComposerMentionEdit] that also keeps each drawn emoji whole. */
    fun repair(
        old: TextFieldValue,
        proposed: TextFieldValue,
        clampMentionSelection: Boolean,
    ): TextFieldValue = repairComposerMentionEdit(old, proposed, clampMentionSelection, painters.keys)
}

/** The drawn emoji for [text], resolved with the same installed and chat sets as the picker and suggestions. */
@Composable
internal fun rememberComposerEmoji(
    text: String,
    installed: InstalledEmojiPicker?,
    conversation: ConversationEmojiPicker?,
): ComposerEmoji {
    val library = rememberComposerEmojiLibrary(installed, conversation)
    return ComposerEmoji(rememberComposerEmojiPainters(text, library))
}

/** Rendered shortcodes in [text] whose artwork is ready, with their painters. Codes still loading stay as text. */
@Composable
internal fun rememberComposerEmojiPainters(
    text: String,
    library: CustomEmojiSet = LocalCustomEmoji.current,
): Map<String, Painter> {
    val shortcodes = remember(library) { composerEmojiShortcodes(library) }
    val codes = remember(text, shortcodes) { composerEmojiRanges(text, shortcodes).map { it.item }.distinct() }
    if (codes.isEmpty()) return emptyMap()
    val painters = LinkedHashMap<String, Painter>(codes.size)
    for (code in codes) {
        key(code) {
            composerEmojiArtwork(code, library)?.let { art ->
                rememberEmojiArtPainterOrNull(art)?.let { painters[code] = it }
            }
        }
    }
    return painters
}

/** Draws each emoji slot's artwork over the field's text, using the slots annotated in [layout]'s own text. */
internal fun Modifier.composerEmojiArtwork(
    painters: Map<String, Painter>,
    layout: () -> TextLayoutResult?,
): Modifier =
    drawWithContent {
        drawContent()
        if (painters.isNotEmpty()) layout()?.let { drawComposerEmoji(it, painters) }
    }

private fun DrawScope.drawComposerEmoji(
    layout: TextLayoutResult,
    painters: Map<String, Painter>,
) {
    val text = layout.layoutInput.text
    for (slot in text.getStringAnnotations(COMPOSER_EMOJI_TAG, 0, text.length)) {
        val painter = painters[slot.item]
        val box = layout.getBoundingBox(slot.start)
        // The em space is exactly one em wide, the same box message bubbles give inline artwork.
        val side = minOf(box.width, box.height)
        if (painter != null && side > 0f) {
            translate(box.center.x - side / 2, box.center.y - side / 2) {
                with(painter) { draw(Size(side, side)) }
            }
        }
    }
}
