package dev.ipf.whitenoise.android.ui

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.VerbatimTtsAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.em
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.outsideRanges
import dev.ipf.whitenoise.android.core.rawCodeRanges

/** Artwork one `:shortcode:` renders as. */
@Immutable
internal sealed interface EmojiArt {
    /** Artwork shipped in the APK. */
    data class Bundled(
        @DrawableRes val drawable: Int,
    ) : EmojiArt

    /** A decoded image: the user's own file or an attachment a message defined. */
    class Decoded(
        val image: ImageBitmap,
    ) : EmojiArt

    /**
     * Validated local emoji artwork decoded lazily through a byte-bounded trimmable cache.
     * [key] changes whenever the backing file is replaced so Compose reloads fresh pixels.
     */
    class Deferred(
        val key: Any,
        val peek: () -> ImageBitmap?,
        val load: suspend () -> ImageBitmap?,
    ) : EmojiArt
}

/** Shortcodes this device defines from the user's files. */
internal val LocalCustomEmoji = compositionLocalOf { CustomEmojiSet.Empty }

/**
 * Shortcodes the exact surrounding message defines through NIP-30 `emoji` tags, and the message
 * attachments that carry them. Other messages, reactions and identity labels need their own source.
 */
@Immutable
internal class ReceivedEmoji(
    val art: Map<String, EmojiArt>,
    val attachmentIndexes: Set<Int>,
) {
    companion object {
        val None = ReceivedEmoji(emptyMap(), emptySet())
    }
}

internal val LocalReceivedEmoji = compositionLocalOf { ReceivedEmoji.None }

/**
 * `:shortcode:` emoji: bundled artwork, then user files and emoji a message defined.
 * Alternate text retains authored copy, speech and selection offsets.
 */
internal object EmojiShortcodes {
    const val LITERAL_TAG = "emoji-shortcode-literal"
    const val MAX_CODE_LENGTH = 64

    private class Builtin(
        @DrawableRes val drawable: Int,
        @StringRes val name: Int,
    )

    private val definitions =
        linkedMapOf(
            ":marmot:" to Builtin(R.drawable.builtin_emoji_marmot, R.string.emoji_name_marmot),
            ":wn:" to Builtin(R.drawable.builtin_emoji_wn, R.string.white_noise),
            ":marmot_classic:" to Builtin(R.drawable.builtin_emoji_marmot_classic, R.string.emoji_name_marmot_classic),
            ":marmot_wave:" to Builtin(R.drawable.builtin_emoji_marmot_wave, R.string.emoji_name_marmot_wave),
            ":marmot_yes:" to Builtin(R.drawable.builtin_emoji_marmot_yes, R.string.emoji_name_marmot_yes),
            ":marmot_laugh:" to Builtin(R.drawable.builtin_emoji_marmot_laugh, R.string.emoji_name_marmot_laugh),
            ":marmot_love:" to Builtin(R.drawable.builtin_emoji_marmot_love, R.string.emoji_name_marmot_love),
            ":marmot_party:" to Builtin(R.drawable.builtin_emoji_marmot_party, R.string.emoji_name_marmot_party),
            ":marmot_fire:" to Builtin(R.drawable.builtin_emoji_marmot_fire, R.string.emoji_name_marmot_fire),
            ":marmot_wow:" to Builtin(R.drawable.builtin_emoji_marmot_wow, R.string.emoji_name_marmot_wow),
            ":marmot_smirk:" to Builtin(R.drawable.builtin_emoji_marmot_smirk, R.string.emoji_name_marmot_smirk),
            ":marmot_cry:" to Builtin(R.drawable.builtin_emoji_marmot_cry, R.string.emoji_name_marmot_cry),
            ":marmot_angry:" to Builtin(R.drawable.builtin_emoji_marmot_angry, R.string.emoji_name_marmot_angry),
        )

    val builtins: List<String> = definitions.keys.toList()

    private val shortcodePattern = Regex(":[A-Za-z0-9_-]{1,$MAX_CODE_LENGTH}:")

    // appendInlineContent's tag is internal to Compose; read it back once.
    internal val inlineContentTag =
        buildAnnotatedString { appendInlineContent(":x:", ":x:") }
            .getStringAnnotations(0, 3)
            .single()
            .tag

    fun isShortcode(text: String): Boolean = shortcodePattern.matches(text)

    /** Bundled pixel marmots, the classic marmot and the White Noise mark. */
    fun builtinDrawable(shortcode: String): Int? = definitions[shortcode]?.drawable

    /**
     * The square part of a bundled image's canvas that holds its artwork, or null when the artwork fills it.
     * Every renderer crops through this, so built-ins match Unicode and custom emoji in the app and in
     * notifications. Each square is the artwork's tight bounding box, centred and padded on its short side.
     */
    fun builtinArtworkRegion(
        @DrawableRes drawable: Int,
    ): IntRect? = artworkRegions[drawable]

    @Suppress("MagicNumber")
    private val artworkRegions: Map<Int, IntRect> =
        buildMap {
            /** A [side]-pixel square crop whose top-left corner is ([x], [y]). */
            fun square(
                x: Int,
                y: Int,
                side: Int,
            ) = IntRect(IntOffset(x, y), IntSize(side, side))
            // 128px pixel-art canvases with transparent margins around each pose.
            for (drawable in listOf(
                R.drawable.builtin_emoji_marmot,
                R.drawable.builtin_emoji_marmot_angry,
                R.drawable.builtin_emoji_marmot_cry,
                R.drawable.builtin_emoji_marmot_fire,
                R.drawable.builtin_emoji_marmot_laugh,
                R.drawable.builtin_emoji_marmot_smirk,
                R.drawable.builtin_emoji_marmot_wow,
            )) {
                put(drawable, square(12, 10, 104))
            }
            put(R.drawable.builtin_emoji_marmot_love, square(12, 18, 104))
            put(R.drawable.builtin_emoji_marmot_party, square(8, 0, 112))
            put(R.drawable.builtin_emoji_marmot_wave, square(4, 8, 112))
            put(R.drawable.builtin_emoji_marmot_yes, square(8, 12, 108))
            // The classic Marmot's 72px canvas includes padding around its 51px artwork.
            put(R.drawable.builtin_emoji_marmot_classic, square(11, 10, 51))
        }

    /** Localized spoken names, with product names kept untranslated. */
    @StringRes
    fun builtinName(shortcode: String): Int? = definitions[shortcode]?.name

    /**
     * Readable text for [emoji] on surfaces that can only show text, never the raw `:shortcode:`.
     * Unicode stays as is, built-ins use their product name and other shortcodes their words. A code
     * with no words, such as `:__:`, keeps its exact value so TalkBack never announces a blank.
     */
    fun plainLabel(
        emoji: String,
        resources: Resources,
    ): String =
        if (isShortcode(emoji)) {
            builtinName(emoji)?.let(resources::getString)
                ?: emoji
                    .trim(':')
                    .replace('_', ' ')
                    .replace('-', ' ')
                    .trim()
                    .ifBlank { emoji }
        } else {
            emoji
        }

    /**
     * [text] as a text-only surface (an accessibility description, a notification, a window title) should read
     * it: every shortcode that renders as artwork becomes its [plainLabel], the way a Unicode emoji is read by name.
     * Codes without artwork and codes in code spans stay exactly as written.
     */
    fun plainText(
        text: String,
        custom: CustomEmojiSet,
        resources: Resources,
        received: Map<String, EmojiArt> = emptyMap(),
    ): String {
        if (':' !in text) return text
        val ranges = presentationRanges(text).filter { art(it.item, custom, received) != null }
        return if (ranges.isEmpty()) {
            text
        } else {
            buildString {
                var source = 0
                for (range in ranges) {
                    append(text, source, range.start)
                    if (lastOrNull()?.isLetterOrDigit() == true) append(' ')
                    append(plainLabel(range.item, resources))
                    source = range.end
                    if (text.getOrNull(source)?.isLetterOrDigit() == true) append(' ')
                }
                append(text, source, text.length)
            }
        }
    }

    /** Bundled shortcodes keep their canonical artwork across local files and received attachments. */
    fun art(
        shortcode: String,
        custom: CustomEmojiSet,
        received: Map<String, EmojiArt>,
    ): EmojiArt? = builtinDrawable(shortcode)?.let(EmojiArt::Bundled) ?: custom[shortcode]?.art ?: received[shortcode]

    /** Prebuilt inline-content entries for all bundled shortcodes, shared across every text leaf. */
    internal val builtinInlineContent: Map<String, InlineTextContent> =
        buildMap(definitions.size * 2) {
            for ((shortcode, def) in definitions) {
                val entry = emojiInlineTextContent(EmojiArt.Bundled(def.drawable))
                put(shortcode, entry)
                put(identityEmojiInlineId(shortcode), entry)
            }
        }

    /**
     * Marks every `:shortcode:` outside code as inline content. Codes without artwork have no
     * entry in [content], so Compose draws their alternate text: the shortcode itself.
     * When [identityOnly] is true, shortcodes use identity-scoped inline IDs that exclude
     * message-received artwork, and colon/backtick-bearing labels are marked literal against
     * downstream re-annotation.
     */
    fun annotate(
        text: AnnotatedString,
        identityOnly: Boolean = false,
    ): AnnotatedString {
        val hasColon = ':' in text.text
        val needsIdentityLiteral = identityOnly && (hasColon || '`' in text.text)
        val alreadyLiteral =
            needsIdentityLiteral &&
                text.getStringAnnotations(LITERAL_TAG, 0, text.length).any {
                    it.start <= 0 && it.end >= text.length
                }
        val matches = if (hasColon && !alreadyLiteral) shortcodePattern.findAll(text.text).toList() else emptyList()
        return if (alreadyLiteral || (matches.isEmpty() && !needsIdentityLiteral)) {
            text
        } else {
            buildAnnotatedString {
                append(text)
                addEmojiShortcodeAnnotations(text, matches, identityOnly)
                if (needsIdentityLiteral) addStringAnnotation(LITERAL_TAG, "", 0, text.length)
            }
        }
    }

    /** Nonliteral shortcodes for non-Compose presentation; reuse the same code/link exclusions. */
    fun presentationShortcodes(text: String): List<String> = presentationRanges(text).map { it.item }.distinct()

    /** Each nonliteral shortcode in [text] with its range, in text order. */
    fun presentationRanges(text: String): List<AnnotatedString.Range<String>> =
        annotate(AnnotatedString(text))
            .getStringAnnotations(0, text.length)
            .filter { it.tag == inlineContentTag }
            .sortedBy { it.start }

    /** Inline artwork for every shortcode defined here, with user files taking precedence. */
    @Composable
    fun content(receivedEmoji: ReceivedEmoji = LocalReceivedEmoji.current): Map<String, InlineTextContent> {
        val custom = LocalCustomEmoji.current
        val received = receivedEmoji.art
        if (received.isEmpty()) return custom.inlineContent
        return remember(custom, received) {
            buildMap(custom.inlineContent.size + received.size) {
                putAll(custom.inlineContent)
                for ((shortcode, art) in received) {
                    if (isShortcode(shortcode) &&
                        !shortcode.startsWith(IDENTITY_EMOJI_INLINE_PREFIX) &&
                        shortcode !in this
                    ) {
                        put(shortcode, emojiInlineTextContent(art))
                    }
                }
            }
        }
    }
}

internal const val IDENTITY_EMOJI_INLINE_PREFIX = "identity-emoji:"

/** Inline-content ID reserved for bundled and device-local artwork inside resolved profile mentions. */
internal fun identityEmojiInlineId(shortcode: String): String = "$IDENTITY_EMOJI_INLINE_PREFIX$shortcode"

private fun AnnotatedString.Builder.addEmojiShortcodeAnnotations(
    text: AnnotatedString,
    matches: List<MatchResult>,
    identityOnly: Boolean,
) {
    if (matches.isEmpty()) return
    val outsideCode = outsideRanges(rawCodeRanges(text.text))
    for (match in matches) {
        val start = match.range.first
        val end = match.range.last + 1
        if (!isLiteralShortcodeRange(text, start, end, outsideCode)) {
            val id = if (identityOnly) identityEmojiInlineId(match.value) else match.value
            // The full shortcode is the alternate text, never U+FFFC.
            addStringAnnotation(EmojiShortcodes.inlineContentTag, id, start, end)
        }
    }
}

private fun isLiteralShortcodeRange(
    text: AnnotatedString,
    start: Int,
    end: Int,
    outsideCode: (Int, Int) -> Boolean,
): Boolean =
    !outsideCode(start, end) ||
        text.getStringAnnotations(EmojiShortcodes.LITERAL_TAG, start, end).isNotEmpty() ||
        text.getStringAnnotations(EmojiShortcodes.inlineContentTag, start, end).isNotEmpty() ||
        text.spanStyles.any {
            it.item.fontFamily == FontFamily.Monospace && start < it.end && end > it.start
        }

private val emojiInlinePlaceholder = Placeholder(1.em, 1.em, PlaceholderVerticalAlign.TextCenter)

internal fun emojiInlineTextContent(art: EmojiArt): InlineTextContent =
    InlineTextContent(emojiInlinePlaceholder) {
        EmojiArtImage(art, contentDescription = null, modifier = Modifier.fillMaxSize())
    }

/** True when [text] carries at least one Compose inline-content annotation. */
internal fun hasEmojiInlineContent(text: AnnotatedString): Boolean =
    text.length > 0 && text.hasStringAnnotations(EmojiShortcodes.inlineContentTag, 0, text.length)

/** Supplies spoken names while keeping the text and its selection offsets intact. */
internal fun AnnotatedString.withSpokenEmojiNames(
    custom: CustomEmojiSet,
    resources: Resources,
): AnnotatedString {
    if (':' !in text) return this
    val ranges =
        EmojiShortcodes
            .presentationRanges(text)
            .filter { EmojiShortcodes.art(it.item, custom, emptyMap()) != null }
    return if (ranges.isEmpty()) {
        this
    } else {
        buildAnnotatedString {
            append(this@withSpokenEmojiNames)
            for (range in ranges) {
                val speech = VerbatimTtsAnnotation(EmojiShortcodes.plainLabel(range.item, resources))
                addTtsAnnotation(speech, range.start, range.end)
            }
        }
    }
}

/** [EmojiShortcodes.plainLabel] in composition, so accessibility text never reads a raw `:shortcode:`. */
@Composable
internal fun emojiPlainLabel(emoji: String): String = EmojiShortcodes.plainLabel(emoji, LocalContext.current.resources)

/** [EmojiShortcodes.plainText] with the device's own emoji, for descriptions built from authored labels. */
@Composable
internal fun emojiPlainText(text: String): String {
    val custom = LocalCustomEmoji.current
    val resources = LocalContext.current.resources
    return remember(text, custom, resources) { EmojiShortcodes.plainText(text, custom, resources) }
}

/** [EmojiShortcodes.plainText] as a function, for descriptions built in loops and callbacks. */
@Composable
internal fun rememberEmojiPlainText(): (String) -> String {
    val custom = LocalCustomEmoji.current
    val resources = LocalContext.current.resources
    return remember(custom, resources) { { text -> EmojiShortcodes.plainText(text, custom, resources) } }
}

/** Draws one emoji's artwork. */
@Suppress("FunctionNaming")
@Composable
internal fun EmojiArtImage(
    art: EmojiArt,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    Image(rememberEmojiArtPainter(art), contentDescription, modifier)
}

/**
 * Reuses the same decoded artwork and bundled crop in an image or a decorative draw layer, returning null while
 * [EmojiArt.Deferred] artwork is still loading or cannot be decoded. [filterQuality] lets a large rendering scale
 * pixel art without smoothing; inline text keeps the default.
 */
@Composable
internal fun rememberEmojiArtPainterOrNull(
    art: EmojiArt,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
): Painter? =
    when (art) {
        is EmojiArt.Bundled -> {
            val region = EmojiShortcodes.builtinArtworkRegion(art.drawable)
            if (region != null || filterQuality != DrawScope.DefaultFilterQuality) {
                val bitmap = ImageBitmap.imageResource(art.drawable)
                val source = region ?: IntRect(IntOffset.Zero, IntSize(bitmap.width, bitmap.height))
                remember(bitmap, source, filterQuality) {
                    BitmapPainter(bitmap, source.topLeft, source.size, filterQuality)
                }
            } else {
                painterResource(art.drawable)
            }
        }
        is EmojiArt.Decoded -> remember(art, filterQuality) { BitmapPainter(art.image, filterQuality = filterQuality) }
        is EmojiArt.Deferred ->
            key(art.key) {
                val cached = art.peek()
                val bitmap by produceState(initialValue = cached) {
                    if (value == null) value = art.load()
                }
                remember(bitmap, filterQuality) {
                    bitmap?.let { BitmapPainter(it, filterQuality = filterQuality) }
                }
            }
    }

/**
 * Reuses the same decoded artwork and bundled crop in an image or a decorative draw layer. [filterQuality] lets a
 * large rendering scale pixel art without smoothing; inline text keeps the default.
 */
@Composable
internal fun rememberEmojiArtPainter(
    art: EmojiArt,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
): Painter = rememberEmojiArtPainterOrNull(art, filterQuality) ?: EmptyEmojiPainter

/** Transparent placeholder painter preserving layout bounds while lazy custom-emoji pixels decode off-main. */
private object EmptyEmojiPainter : Painter() {
    override val intrinsicSize: Size = Size.Unspecified

    override fun DrawScope.onDraw() = Unit
}
