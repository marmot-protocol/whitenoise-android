@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiGlyph
import dev.ipf.whitenoise.android.ui.conversation.reactions.reactionSourceBounds
import dev.ipf.whitenoise.android.ui.emojiPlainLabel
import dev.ipf.whitenoise.android.ui.theme.InteractionStateOpacity
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.outlineSelectionColor
import kotlin.math.ceil

private const val FOCUSED_MORE_DISC_ALPHA = 0.08f
private val FocusedReactionRailInset = 4.dp
private val FocusedReactionSizingStep = 2.dp

// The requested quick-reaction layout: at most two rows of buttons (#3279).
private const val FOCUSED_REACTION_MAX_ROWS = 2
private const val STANDARD_REACTION_TARGETS = RecentEmojiList.QuickLimit + 1 // Includes the picker.
private val FocusedReactionItemSpacing = 4.dp
private val FocusedReactionTargetSize = 48.dp
private val FocusedReactionStateLayerSize = 40.dp
private val FocusedReactionSelectedFillSize = 36.dp
internal val FocusedReactionEmojiSize = 28.dp
private val FocusedMoreIconSize = 24.dp
internal const val FOCUSED_REACTION_RAIL_TEST_TAG = "focused-reaction-rail"

/** Borrow up to 8dp from either gutter only if it keeps every full-size button on one row. */
internal fun focusedReactionRailWidth(
    itemCount: Int,
    columnWidth: Dp,
    targetSize: Dp,
): Dp {
    if (itemCount != STANDARD_REACTION_TARGETS) return columnWidth
    val singleRow = targetSize * itemCount + FocusedReactionRailInset * 2
    // Keep the inset equal on both sides. Halving an odd deficit can round both insets up and lose a pixel.
    val wider = columnWidth + FocusedStackHorizontalPadding
    return if (singleRow > columnWidth && singleRow <= wider) wider else columnWidth
}

/** Remove gaps before wrapping full-size targets. The glyphs still have their own inset. */
private fun focusedReactionGap(
    itemCount: Int,
    availableWidth: Dp,
    targetSize: Dp,
): Dp {
    if (itemCount != STANDARD_REACTION_TARGETS) return FocusedReactionItemSpacing
    val spare = availableWidth - targetSize * itemCount
    val gaps = FocusedReactionItemSpacing * (itemCount - 1)
    return if (spare >= 0.dp && spare < gaps) 0.dp else FocusedReactionItemSpacing
}

/**
 * Balances the reaction rail over as few rows as the width allows, so every configured choice keeps
 * at least its [targetSize] instead of being pushed past a scrolling edge that announces nothing.
 *
 * A width that fits everything keeps the single row the rail has always been. Otherwise the items
 * are spread evenly — six reactions plus the full picker become 4 and 3 rather than 6 and a lone
 * trailing button. A larger app text size grows [targetSize], so fewer fit on each row.
 */
internal fun focusedReactionItemsPerRow(
    itemCount: Int,
    availableWidth: Dp,
    targetSize: Dp = FocusedReactionTargetSize,
): Int {
    if (itemCount <= 1) return itemCount.coerceAtLeast(1)
    val gap = focusedReactionGap(itemCount, availableWidth, targetSize)
    val fitting = ((availableWidth + gap) / (targetSize + gap)).toInt().coerceAtLeast(1)
    // A width that holds everything leaves one row, and the even split then returns every item.
    val rows = ceil(itemCount.toFloat() / fitting).toInt()
    return ceil(itemCount.toFloat() / rows).toInt()
}

/**
 * Sizes for the reaction rail at the current text size. At 100% they are the 28dp emoji, 48dp target, 40dp
 * state layer, 36dp selected disc and 24dp picker icon, and a larger app or system text size grows each of
 * them by the same amount as the emoji, so the space around every glyph stays compact (#3279).
 */
@Immutable
internal data class FocusedReactionSizing(
    val emoji: Dp,
    val target: Dp,
    val stateLayer: Dp,
    val selectedFill: Dp,
    val moreIcon: Dp,
) {
    /** The rail's height for [itemCount] targets wrapped across [availableWidth], including its inset. */
    fun railHeight(
        itemCount: Int,
        availableWidth: Dp,
    ): Dp {
        val rows = rows(itemCount, availableWidth)
        return target * rows + FocusedReactionItemSpacing * (rows - 1) + FocusedReactionRailInset * 2
    }

    /** How many rows [itemCount] targets wrap into across a rail [availableWidth] wide, including its inset. */
    fun rows(
        itemCount: Int,
        availableWidth: Dp,
    ): Int {
        val perRow = focusedReactionItemsPerRow(itemCount, availableWidth - FocusedReactionRailInset * 2, target)
        return ceil(itemCount.toFloat() / perRow).toInt().coerceAtLeast(1)
    }

    /** Whether [itemCount] targets fit [railWidth] in at most two rows and within [maxRailHeight]. */
    fun fits(
        itemCount: Int,
        railWidth: Dp,
        maxRailHeight: Dp,
    ): Boolean =
        rows(itemCount, railWidth) <= FOCUSED_REACTION_MAX_ROWS &&
            railHeight(itemCount, railWidth) <= maxRailHeight

    companion object {
        /** Sizing for an emoji drawn at [emoji], never smaller than the 100% sizes or larger than double them. */
        fun forEmoji(emoji: Dp): FocusedReactionSizing {
            val clamped = emoji.coerceIn(FocusedReactionEmojiSize, FocusedReactionEmojiSize * 2)
            val growth = clamped - FocusedReactionEmojiSize
            return FocusedReactionSizing(
                emoji = clamped,
                target = FocusedReactionTargetSize + growth,
                stateLayer = FocusedReactionStateLayerSize + growth,
                selectedFill = FocusedReactionSelectedFillSize + growth,
                moreIcon = FocusedMoreIconSize + growth,
            )
        }

        /**
         * The largest sizing up to [emoji] whose rail of [itemCount] targets across [railWidth] keeps to two rows
         * and stays within [maxRailHeight] (#3279). A larger text size grows the targets only while every choice
         * still fits on two rows. It never goes below the 100% sizes, so every target keeps at least 48dp.
         */
        fun fitting(
            emoji: Dp,
            itemCount: Int,
            railWidth: Dp,
            maxRailHeight: Dp,
        ): FocusedReactionSizing {
            var sizing = forEmoji(emoji)
            while (sizing.emoji > FocusedReactionEmojiSize && !sizing.fits(itemCount, railWidth, maxRailHeight)) {
                sizing = forEmoji(sizing.emoji - FocusedReactionSizingStep)
            }
            return sizing
        }
    }
}

/**
 * Quick reactions on the menu-group surface, sized by [FocusedReactionSizing] from the app's text size.
 * The rail wraps rather than scrolling horizontally, because a sixth configured reaction used to sit
 * beyond the viewport at the compact 360dp width with no affordance that it was there at all.
 * It spans the stack's full width (#3279). Every row, the last included, divides that width into equal
 * targets with compact gaps, so each button is wider than its glyph instead of floating in empty space.
 * A rail that fits on one row caps each button at twice its height, so a sparse rail stays a centered
 * cluster of compact buttons rather than two far-apart glyphs. Once the choices wrap, every row fills.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList")
internal fun FocusedReactionRail(
    quickReactions: List<String>,
    sizing: FocusedReactionSizing,
    selectedReactions: Set<String>,
    onReact: (String) -> Unit,
    onMoreReactions: () -> Unit,
    onReactionOrigin: ((String, androidx.compose.ui.geometry.Rect) -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(FOCUSED_REACTION_RAIL_TEST_TAG),
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MenuDefaults.groupStandardContainerColor,
        tonalElevation = MenuDefaults.TonalElevation,
        shadowElevation = MenuDefaults.ShadowElevation,
    ) {
        BoxWithConstraints(modifier = Modifier.padding(FocusedReactionRailInset)) {
            // The full picker travels with the reactions, so it wraps with them instead of
            // competing with them for one row's worth of width.
            val count = quickReactions.size + 1
            val perRow = focusedReactionItemsPerRow(count, maxWidth, sizing.target)
            val gap = focusedReactionGap(count, maxWidth, sizing.target)
            val wraps = count > perRow
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(FocusedReactionItemSpacing),
                maxItemsInEachRow = perRow,
            ) {
                // A fixed weighted width would ignore the cap, so a single-row target fills its share up to it.
                val cell =
                    if (wraps) {
                        Modifier.weight(1f)
                    } else {
                        Modifier.weight(1f, fill = false).widthIn(max = sizing.target * 2).fillMaxWidth()
                    }
                quickReactions.forEach { emoji ->
                    var reactionBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
                    FocusedReactionTarget(
                        emoji = emoji,
                        selected = emoji in selectedReactions,
                        sizing = sizing,
                        modifier = cell,
                        onGlyphBounds = { reactionBounds = it },
                        onClick = {
                            reactionBounds?.let { onReactionOrigin?.invoke(emoji, it) }
                            onReact(emoji)
                        },
                    )
                }
                FocusedMoreReactionsTarget(sizing = sizing, modifier = cell, onClick = onMoreReactions)
            }
        }
    }
}

/** One quick-reaction emoji target, as wide as its share of the row and [sizing]'s target tall. */
@Composable
@Suppress("LongParameterList")
private fun FocusedReactionTarget(
    emoji: String,
    selected: Boolean,
    sizing: FocusedReactionSizing,
    modifier: Modifier,
    onGlyphBounds: (androidx.compose.ui.geometry.Rect) -> Unit = {},
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val description = emojiPlainLabel(emoji)
    Box(
        modifier =
            modifier
                .height(sizing.target)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ).semantics {
                    this.selected = selected
                    contentDescription = description
                }.testTag("$MESSAGE_ACTION_REACTION_TEST_TAG:$emoji"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(sizing.stateLayer)
                    .clip(CircleShape)
                    .background(
                        if (pressed) {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = InteractionStateOpacity.PRESSED_OR_FOCUSED)
                        } else {
                            Color.Transparent
                        },
                    ).indication(interactionSource, ripple()),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier.size(sizing.selectedFill),
                shape = CircleShape,
                color =
                    if (selected) {
                        outlineSelectionColor(MaterialTheme.colorScheme.primaryContainer)
                    } else {
                        Color.Transparent
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    MeasuredReactionGlyph(emoji, sizing.emoji, onGlyphBounds)
                }
            }
        }
    }
}

/**
 * Reports the rendered glyph square, including already-decoded custom artwork.
 * The target already announces the reaction's name, so the glyph adds no second one (#3292).
 */
@Composable
private fun MeasuredReactionGlyph(
    emoji: String,
    size: Dp,
    onBounds: (androidx.compose.ui.geometry.Rect) -> Unit,
) {
    val artwork =
        dev.ipf.whitenoise.android.ui.EmojiShortcodes.art(
            emoji,
            dev.ipf.whitenoise.android.ui.LocalCustomEmoji.current,
            emptyMap(),
        )
    val missingArtwork = emoji.startsWith(":") && emoji.endsWith(":") && artwork == null
    EmojiGlyph(
        emoji,
        size = size,
        modifier =
            Modifier
                .clearAndSetSemantics {}
                .reactionSourceBounds { bounds ->
                    onBounds(if (missingArtwork) androidx.compose.ui.geometry.Rect.Zero else bounds)
                },
    )
}

/** Opens the full emoji picker, sized like the reaction targets beside it. */
@Composable
private fun FocusedMoreReactionsTarget(
    sizing: FocusedReactionSizing,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val moreReactions = stringResource(R.string.open_emoji_picker)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier =
            modifier
                .height(sizing.target)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ).semantics { contentDescription = moreReactions },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(sizing.stateLayer)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = FOCUSED_MORE_DISC_ALPHA))
                    .background(
                        if (pressed) {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = InteractionStateOpacity.PRESSED_OR_FOCUSED)
                        } else {
                            Color.Transparent
                        },
                    ).indication(interactionSource, ripple()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_horiz),
                contentDescription = null,
                modifier = Modifier.size(sizing.moreIcon),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
