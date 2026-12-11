package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal const val COMPOSER_SHORTCUT_TARGET_DP = 48f
internal const val COMPOSER_SHORTCUT_MIN_PITCH_DP = 36f
private const val COMPOSER_SHORTCUT_ABSOLUTE_MIN_PITCH_DP = 24f
internal const val COMPOSER_TOOLBAR_GUTTER_DP = 8f
internal const val COMPOSER_TOOLBAR_MIN_GROUP_GAP_DP = 4f
private const val COMPOSER_COLUMN_EPSILON = 0.01f

internal val ComposerShortcutTarget = COMPOSER_SHORTCUT_TARGET_DP.dp
internal val ComposerShortcutPitch = ComposerShortcutTarget
internal val ComposerShortcutMinPitch = COMPOSER_SHORTCUT_MIN_PITCH_DP.dp
internal val ComposerShortcutIconSize = 24.dp
internal val ComposerToolbarGutter = COMPOSER_TOOLBAR_GUTTER_DP.dp
internal val ComposerToolbarMaximumHeight = 144.dp
internal val ComposerMinimumTextWidth = 96.dp

/**
 * Resolved single-source geometry for the configured composer toolbar.
 * Adaptive [slotPitch] trims horizontal whitespace between 24 dp icons down to [COMPOSER_SHORTCUT_MIN_PITCH_DP]
 * before wrapping to an additional row, keeping primary actions anchored on one clean bottom row whenever possible.
 */
internal data class ComposerToolbarLayoutPlan(
    val separateRow: Boolean,
    val slotPitch: Float,
    val leadingColumns: Int,
    val trailingColumns: Int,
    val leadingWidth: Float,
    val trailingWidth: Float,
    val leadingRows: Int,
    val trailingRows: Int,
    val rows: Int,
    val height: Float,
) {
    /** Extra vertical height beyond one 48 dp action row. */
    val extraHeight: Float get() = (height - COMPOSER_SHORTCUT_TARGET_DP).coerceAtLeast(0f)
}

/** Whole columns of [pitch] that fit inside [width], guarded against floating-point subtraction rounding. */
internal fun composerToolbarColumns(
    width: Float,
    pitch: Float = COMPOSER_SHORTCUT_TARGET_DP,
): Int {
    val safePitch = pitch.coerceAtLeast(1f)
    return floor((width + COMPOSER_COLUMN_EPSILON) / safePitch).toInt().coerceAtLeast(1)
}

/**
 * Whether [actionCount] shortcuts require a dedicated bottom toolbar row below the editor.
 * Resting inline rows preserve full 48 dp targets and generous text width; crowded toolbars expand to a
 * dedicated row where horizontal spacing adapts between 48 dp and 36 dp before wrapping.
 */
internal fun composerToolbarRequiresSeparateRow(
    width: Float,
    actionCount: Int,
    protectedWidth: Float,
    minimumTextWidth: Float,
    layout: ComposerToolbarLayout,
): Boolean =
    when {
        layout == ComposerToolbarLayout.AlwaysExpanded -> true
        actionCount <= 0 -> false
        else -> {
            val inlineRoom = width - protectedWidth - minimumTextWidth - COMPOSER_TOOLBAR_GUTTER_DP
            inlineRoom < actionCount * COMPOSER_SHORTCUT_TARGET_DP
        }
    }

/**
 * Whether [actionCount] actions all keep a visible target in a compact row's [room] for actions.
 * Draft jumps are admitted to a compact row only when every configured action fits without overflow.
 */
internal fun composerCompactRowFits(
    room: Float,
    actionCount: Int,
    pitch: Float = COMPOSER_SHORTCUT_TARGET_DP,
): Boolean = room >= actionCount * pitch + COMPOSER_TOOLBAR_GUTTER_DP

/**
 * Allocates integer columns across [totalColumns] for start ([leadingCount]) and end ([trailingCount]) groups.
 * Minimizes the tallest group's row count, then total row count across both sides, then proportional imbalance.
 */
internal fun composerToolbarColumnSplit(
    totalColumns: Int,
    leadingCount: Int,
    trailingCount: Int,
): Pair<Int, Int> =
    when {
        leadingCount <= 0 && trailingCount <= 0 -> 0 to 0
        trailingCount <= 0 -> minOf(leadingCount, totalColumns.coerceAtLeast(1)) to 0
        leadingCount <= 0 -> 0 to minOf(trailingCount, totalColumns.coerceAtLeast(1))
        else -> {
            val budget = totalColumns.coerceAtLeast(2)
            val maxTrailing = minOf(trailingCount, budget - 1)
            var bestLeading = 1
            var bestTrailing = 1
            var bestMaxRows = Int.MAX_VALUE
            var bestTotalRows = Int.MAX_VALUE
            var bestImbalance = Float.MAX_VALUE
            for (trailingCols in 1..maxTrailing) {
                val leadingCols = minOf(leadingCount, budget - trailingCols).coerceAtLeast(1)
                val leadingRows = composerToolbarRowsForColumns(leadingCount, leadingCols)
                val trailingRows = composerToolbarRowsForColumns(trailingCount, trailingCols)
                val maxRows = maxOf(leadingRows, trailingRows)
                val totalRows = leadingRows + trailingRows
                val imbalance = abs(leadingCols.toFloat() / leadingCount - trailingCols.toFloat() / trailingCount)
                val better =
                    maxRows < bestMaxRows ||
                        (maxRows == bestMaxRows && totalRows < bestTotalRows) ||
                        (maxRows == bestMaxRows && totalRows == bestTotalRows && imbalance < bestImbalance - 0.001f)
                if (better) {
                    bestLeading = leadingCols
                    bestTrailing = trailingCols
                    bestMaxRows = maxRows
                    bestTotalRows = totalRows
                    bestImbalance = imbalance
                }
            }
            bestLeading to bestTrailing
        }
    }

/** Groups the immutable layout inputs shared between the resting and dedicated-row toolbar passes. */
internal data class ComposerToolbarLayoutInputs(
    val surfaceWidth: Float,
    val leadingCount: Int,
    val trailingCount: Int,
    val protectedWidth: Float,
    val minimumTextWidth: Float,
    val layout: ComposerToolbarLayout,
    val multilineControlsSuppressed: Boolean,
    val heightLimit: Float,
) {
    /** Resolves this toolbar's geometry either for its resting inline check or on its dedicated bottom row. */
    fun resolve(onDedicatedRow: Boolean = false): ComposerToolbarLayoutPlan =
        resolveComposerToolbarLayout(
            surfaceWidth = surfaceWidth,
            leadingCount = leadingCount,
            trailingCount = trailingCount,
            protectedWidth = protectedWidth,
            minimumTextWidth = minimumTextWidth,
            layout = layout,
            multilineControlsSuppressed = multilineControlsSuppressed,
            heightLimit = heightLimit,
            onDedicatedRow = onDedicatedRow,
        )
}

/**
 * Resolves the complete composer toolbar layout for the current surface width, group counts, and mode.
 * When [onDedicatedRow] is true (always-expanded, crowded, or actively editing), the toolbar uses the full
 * bottom-row width and adapts [ComposerToolbarLayoutPlan.slotPitch] smoothly between 48 dp and 36 dp before wrapping.
 */
@Suppress("LongParameterList") // Pure value inputs representing the composer's layout constraints.
internal fun resolveComposerToolbarLayout(
    surfaceWidth: Float,
    leadingCount: Int,
    trailingCount: Int,
    protectedWidth: Float,
    minimumTextWidth: Float,
    layout: ComposerToolbarLayout,
    multilineControlsSuppressed: Boolean,
    heightLimit: Float,
    onDedicatedRow: Boolean = false,
): ComposerToolbarLayoutPlan {
    val totalCount = (leadingCount + trailingCount).coerceAtLeast(0)
    return when {
        totalCount == 0 ->
            emptyToolbarPlan(
                separateRow = layout == ComposerToolbarLayout.AlwaysExpanded && !multilineControlsSuppressed,
            )
        multilineControlsSuppressed ->
            resolveCompactShortHeightPlan(
                surfaceWidth = surfaceWidth,
                leadingCount = leadingCount,
                trailingCount = trailingCount,
                protectedWidth = protectedWidth,
                minimumTextWidth = minimumTextWidth,
            )
        else -> {
            val separateRow =
                composerToolbarRequiresSeparateRow(
                    width = surfaceWidth,
                    actionCount = totalCount,
                    protectedWidth = protectedWidth,
                    minimumTextWidth = minimumTextWidth,
                    layout = layout,
                )
            if (separateRow || onDedicatedRow) {
                resolveDedicatedRowPlan(
                    separateRow = separateRow,
                    groupRoom = (surfaceWidth - protectedWidth).coerceAtLeast(0f),
                    leadingCount = leadingCount,
                    trailingCount = trailingCount,
                    heightLimit = heightLimit,
                )
            } else {
                singleRowPlan(false, COMPOSER_SHORTCUT_TARGET_DP, leadingCount, trailingCount)
            }
        }
    }
}

private fun emptyToolbarPlan(separateRow: Boolean) =
    ComposerToolbarLayoutPlan(
        separateRow = separateRow,
        slotPitch = COMPOSER_SHORTCUT_TARGET_DP,
        leadingColumns = 0,
        trailingColumns = 0,
        leadingWidth = 0f,
        trailingWidth = 0f,
        leadingRows = 1,
        trailingRows = 1,
        rows = 1,
        height = COMPOSER_SHORTCUT_TARGET_DP,
    )

private fun resolveDedicatedRowPlan(
    separateRow: Boolean,
    groupRoom: Float,
    leadingCount: Int,
    trailingCount: Int,
    heightLimit: Float,
): ComposerToolbarLayoutPlan {
    val totalCount = leadingCount + trailingCount
    val hasBoth = leadingCount > 0 && trailingCount > 0
    val preferredGap = if (hasBoth) COMPOSER_TOOLBAR_GUTTER_DP else 0f
    val minGap = if (hasBoth) COMPOSER_TOOLBAR_MIN_GROUP_GAP_DP else 0f
    val singleRowAvailable = (groupRoom - minGap).coerceAtLeast(0f)
    val singleRowPitch = floor((singleRowAvailable + COMPOSER_COLUMN_EPSILON) / totalCount)
    return when {
        !groupRoom.isFinite() || totalCount * COMPOSER_SHORTCUT_TARGET_DP + preferredGap <= groupRoom ->
            singleRowPlan(separateRow, COMPOSER_SHORTCUT_TARGET_DP, leadingCount, trailingCount)
        singleRowPitch >= COMPOSER_SHORTCUT_MIN_PITCH_DP -> {
            val clamped = singleRowPitch.coerceIn(COMPOSER_SHORTCUT_MIN_PITCH_DP, COMPOSER_SHORTCUT_TARGET_DP)
            singleRowPlan(separateRow, clamped, leadingCount, trailingCount)
        }
        else -> {
            val maxColumns =
                floor((singleRowAvailable + COMPOSER_COLUMN_EPSILON) / COMPOSER_SHORTCUT_MIN_PITCH_DP)
                    .toInt()
                    .coerceAtLeast(if (hasBoth) 2 else 1)
            val (leadingCols, trailingCols) = composerToolbarColumnSplit(maxColumns, leadingCount, trailingCount)
            val usedCols = (leadingCols + trailingCols).coerceAtLeast(1)
            // Stay within [36..48 dp] whenever the chosen columns fit; drop toward 24 dp only on ultra-narrow windows,
            // and never emit group widths wider than the true available room (even below 24 dp per column).
            val rawPitch = floor((singleRowAvailable + COMPOSER_COLUMN_EPSILON) / usedCols)
            val pitch =
                if (rawPitch >= COMPOSER_SHORTCUT_ABSOLUTE_MIN_PITCH_DP) {
                    rawPitch.coerceIn(COMPOSER_SHORTCUT_ABSOLUTE_MIN_PITCH_DP, COMPOSER_SHORTCUT_TARGET_DP)
                } else {
                    floor((groupRoom + COMPOSER_COLUMN_EPSILON) / usedCols)
                        .coerceIn(0f, COMPOSER_SHORTCUT_ABSOLUTE_MIN_PITCH_DP)
                }
            val leadingRows = composerToolbarRowsForColumns(leadingCount, leadingCols)
            val trailingRows = composerToolbarRowsForColumns(trailingCount, trailingCols)
            val rows = maxOf(leadingRows, trailingRows)
            val visibleRows = minOf(rows, composerToolbarFittingRows(heightLimit.dp))
            ComposerToolbarLayoutPlan(
                separateRow = separateRow,
                slotPitch = pitch,
                leadingColumns = leadingCols,
                trailingColumns = trailingCols,
                leadingWidth = leadingCols * pitch,
                trailingWidth = trailingCols * pitch,
                leadingRows = leadingRows,
                trailingRows = trailingRows,
                rows = rows,
                height = composerToolbarStackHeight(visibleRows).value,
            )
        }
    }
}

private fun resolveCompactShortHeightPlan(
    surfaceWidth: Float,
    leadingCount: Int,
    trailingCount: Int,
    protectedWidth: Float,
    minimumTextWidth: Float,
): ComposerToolbarLayoutPlan {
    val totalCount = leadingCount + trailingCount
    val room = (surfaceWidth - protectedWidth - minimumTextWidth - COMPOSER_TOOLBAR_GUTTER_DP).coerceAtLeast(0f)
    val fitPitch = floor((room + COMPOSER_COLUMN_EPSILON) / totalCount)
    return when {
        !surfaceWidth.isFinite() ->
            singleRowPlan(false, COMPOSER_SHORTCUT_TARGET_DP, leadingCount, trailingCount)
        fitPitch >= COMPOSER_SHORTCUT_MIN_PITCH_DP -> {
            val pitch = fitPitch.coerceIn(COMPOSER_SHORTCUT_MIN_PITCH_DP, COMPOSER_SHORTCUT_TARGET_DP)
            singleRowPlan(false, pitch, leadingCount, trailingCount)
        }
        else -> {
            val pitch = COMPOSER_SHORTCUT_MIN_PITCH_DP
            val maxVisibleCols = floor((room + COMPOSER_COLUMN_EPSILON) / pitch).toInt().coerceAtLeast(1)
            val (leadingCols, trailingCols) =
                when {
                    leadingCount <= 0 -> 0 to minOf(trailingCount, maxVisibleCols)
                    trailingCount <= 0 -> minOf(leadingCount, maxVisibleCols) to 0
                    maxVisibleCols == 1 -> 1 to 1
                    else -> composerToolbarColumnSplit(maxVisibleCols, leadingCount, trailingCount)
                }
            ComposerToolbarLayoutPlan(
                separateRow = false,
                slotPitch = pitch,
                leadingColumns = leadingCols,
                trailingColumns = trailingCols,
                leadingWidth = leadingCols * pitch,
                trailingWidth = trailingCols * pitch,
                leadingRows = 1,
                trailingRows = 1,
                rows = 1,
                height = COMPOSER_SHORTCUT_TARGET_DP,
            )
        }
    }
}

private fun singleRowPlan(
    separateRow: Boolean,
    pitch: Float,
    leadingCount: Int,
    trailingCount: Int,
) = ComposerToolbarLayoutPlan(
    separateRow = separateRow,
    slotPitch = pitch,
    leadingColumns = leadingCount,
    trailingColumns = trailingCount,
    leadingWidth = leadingCount * pitch,
    trailingWidth = trailingCount * pitch,
    leadingRows = 1,
    trailingRows = 1,
    rows = 1,
    height = COMPOSER_SHORTCUT_TARGET_DP,
)

private fun composerToolbarRowsForColumns(
    actionCount: Int,
    columns: Int,
): Int {
    if (actionCount <= 0) return 1
    return ceil(actionCount.toFloat() / columns.coerceAtLeast(1)).toInt().coerceAtLeast(1)
}
