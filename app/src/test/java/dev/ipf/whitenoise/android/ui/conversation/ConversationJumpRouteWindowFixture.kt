package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.whitenoise.android.state.ConversationWindowFrame
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes

/** This frame advanced [by] revisions with its MDK anchor outcome set to [kind]. */
internal fun ConversationWindowFrame.next(
    kind: ConversationAnchorKindFfi,
    by: ULong = 1uL,
) = copy(
    revision = revision.copy(sequence = revision.sequence + by),
    anchor = ConversationAnchorOutcomeFfi(kind, 0u),
)

/** A window sidecar whose MDK anchor outcome is [kind]. */
internal fun windowFrame(kind: ConversationAnchorKindFfi) =
    MarmotWindowTestFakes.conversationFrame("Jump route").copy(anchor = ConversationAnchorOutcomeFfi(kind, 0u))
