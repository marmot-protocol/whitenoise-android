package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

/** The list item's text-to-trailing gap, which a trailing action's own touch padding stands in for. */
private val ListItemTrailingGap = 16.dp

/** How far past that gap a trailing action's touch target reaches over the end of the text column. */
private val TrailingActionTextOverlap = 8.dp

/**
 * Pulls a trailing action's touch padding toward the text, through the list item's text-to-trailing gap
 * and [TrailingActionTextOverlap] beyond it, so a 48dp icon button adds 24dp beside the switch and its
 * touch target never reaches the switch. Mirrors in RTL.
 */
internal fun Modifier.overlapListItemTrailingGap(): Modifier =
    layout { measurable, constraints ->
        val overlap = (ListItemTrailingGap + TrailingActionTextOverlap).roundToPx()
        val placeable = measurable.measure(constraints)
        layout((placeable.width - overlap).coerceAtLeast(0), placeable.height) {
            placeable.placeRelative(-overlap, 0)
        }
    }

/** Hyphenated paragraph breaking, so a word too long for a narrow line splits at a syllable. */
private val HyphenatedTextStyle = TextStyle(hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph)

/**
 * Switch rows share their width with a trailing action, so a word wider than its line would otherwise break at an
 * arbitrary character. Text lays out unhyphenated first and only switches to [HyphenatedTextStyle] for the text and
 * constraints whose layout split a word, so rows that fit keep their usual line breaks.
 */
@Suppress("FunctionNaming")
@Composable
internal fun HyphenateOverflowingWords(
    text: String,
    enabled: Boolean,
    content: @Composable (onTextLayout: (TextLayoutResult) -> Unit) -> Unit,
) {
    if (!enabled) {
        content {}
        return
    }
    var hyphenatedAt by remember(text) { mutableStateOf<Constraints?>(null) }
    val onTextLayout: (TextLayoutResult) -> Unit = { result ->
        val constraints = result.layoutInput.constraints
        if (result.layoutInput.style.hyphens == Hyphens.Auto) {
            if (constraints != hyphenatedAt) hyphenatedAt = null
        } else if (result.breaksInsideWord()) {
            hyphenatedAt = constraints
        }
    }
    val style = LocalTextStyle.current
    CompositionLocalProvider(
        LocalTextStyle provides if (hyphenatedAt != null) style.merge(HyphenatedTextStyle) else style,
    ) { content(onTextLayout) }
}

/** Whether this layout split a word across lines; see [breaksInsideWord]. */
internal fun TextLayoutResult.breaksInsideWord(): Boolean {
    val lineEnds = (0 until lineCount).map { getLineEnd(it) }
    return breaksInsideWord(layoutInput.text, lineEnds)
}

/**
 * Whether any line but the last ends between two letters of one word, the break a too-long word forces.
 * Breaks at spaces or after hyphens are ordinary wrapping, and Chinese or Japanese text breaks between
 * characters by design, so neither counts.
 */
internal fun breaksInsideWord(
    text: CharSequence,
    lineEnds: List<Int>,
): Boolean =
    lineEnds.dropLast(1).any { end ->
        end in 1 until text.length && text[end - 1].isSpacedWordLetter() && text[end].isSpacedWordLetter()
    }

/** A letter or digit from a script that separates words with spaces. */
private fun Char.isSpacedWordLetter(): Boolean {
    val script = Character.UnicodeScript.of(code)
    return isLetterOrDigit() && script !in UnspacedScripts
}

private val UnspacedScripts =
    setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
