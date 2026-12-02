package dev.ipf.whitenoise.android.ui.conversation

private const val REQUIRED_STABLE_TAIL_LAYOUT_FRAMES = 2

/**
 * Re-issues the tail scroll while the tail is unmeasured or still under the composer inset, or whenever the
 * layout or tail index changed since the last frame. An identical, already-clear measurement needs none.
 */
internal fun ConversationTailLayout.needsTailCorrection(
    previous: ConversationTailLayout?,
    tailIndex: Int,
    previousTailIndex: Int?,
): Boolean {
    if (measuredTailKey == null || !tailClearsViewportStart) return true
    return this != previous || tailIndex != previousTailIndex
}

/** Preserves reaction geometry; an unready layout or absent prior frame is not stable. */
internal fun ConversationTailLayout.isStableAfter(
    previous: ConversationTailLayout?,
    trigger: ConversationTailSettleTrigger,
): Boolean {
    if (!isReady || previous == null) return false
    return when (trigger) {
        ConversationTailSettleTrigger.RowHeight ->
            lastRowHeightPx == previous.lastRowHeightPx &&
                tailOffsetPx == previous.tailOffsetPx &&
                tailSizePx == previous.tailSizePx &&
                viewportEndOffsetPx == previous.viewportEndOffsetPx
        ConversationTailSettleTrigger.BottomGeometry -> this == previous
    }
}

/** Separates trigger-specific change detection from the bounded settle loop. */
internal fun ConversationTailLayout.observesSettleTrigger(
    trigger: ConversationTailSettleTrigger,
    baselineRowHeightPx: Int?,
    baselineBottomGeometry: ConversationTailBottomGeometry,
): Boolean =
    when (trigger) {
        ConversationTailSettleTrigger.RowHeight ->
            lastRowHeightPx != null && baselineRowHeightPx != null && lastRowHeightPx != baselineRowHeightPx
        ConversationTailSettleTrigger.BottomGeometry -> bottomGeometry != baselineBottomGeometry
    }

/** Requires the trigger, stable geometry, frame budget and optional composer clearance together. */
internal fun ConversationTailLayout.canFinishSettle(
    observedSettleTrigger: Boolean,
    frame: Int,
    minimumSettleFrames: Int,
    stableFrames: Int,
    requireTailClearance: Boolean,
): Boolean =
    observedSettleTrigger &&
        frame >= minimumSettleFrames.coerceAtLeast(1) &&
        stableFrames >= REQUIRED_STABLE_TAIL_LAYOUT_FRAMES &&
        (!requireTailClearance || tailClearsViewportStart)
