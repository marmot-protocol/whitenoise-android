package dev.ipf.whitenoise.android.core.agent

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi

/**
 * One `cut` or `left_out` mark: the agent shortened [field] of the item to fit the 64 KB limit.
 *
 * [amount] is what the agent reports with it: a count for `diffs`, `changes`, `entries` and `descriptions`, a size
 * in bytes for `item` and a `left_out` mark, and the full length for text-like fields. Fields are optional
 * and open-ended, so an unknown [field] still reads as a note.
 */
data class AgentItemCut(
    val field: String,
    val amount: Long,
    /** True for a `left_out` mark, which names a payload the agent did not send at all. */
    val leftOut: Boolean = false,
)

/** Fields the tool rows already explain with their own wording. */
private val HANDLED_CUT_FIELDS = setOf("output", "diffs")

/** Left-out payloads that name an internal part, not something a member can read about. */
private val UNNAMED_LEFT_OUT = setOf("native")

/** A mark is `[kind, field, amount]`. */
private const val CUT_VALUE_COUNT = 3
private const val CUT_AMOUNT_INDEX = 2

/** Every `cut` and `left_out` mark on this record except `output` and `diffs`, sanitized and bounded in tag order. */
internal fun AppMessageRecordFfi.otherCuts(): List<AgentItemCut> = tags.otherCuts()

/** Sanitizes cut tags for agent fields whose rows do not provide their own wording. */
internal fun List<MessageTagFfi>.otherCuts(): List<AgentItemCut> =
    asSequence()
        .mapNotNull { tag ->
            val values = tag.values
            val field =
                values
                    .getOrNull(1)
                    ?.let { AgentItemSanitizer.singleLineOrNull(it, MAX_AGENT_SHORT_TEXT_LENGTH) }
                    ?: return@mapNotNull null
            val amount = values.getOrNull(CUT_AMOUNT_INDEX)?.toLongOrNull()
            when {
                values.firstOrNull() == "cut" && values.size >= CUT_VALUE_COUNT && field !in HANDLED_CUT_FIELDS ->
                    amount?.let { AgentItemCut(field, it) }
                values.firstOrNull() == "left_out" && values.size >= CUT_VALUE_COUNT && field !in UNNAMED_LEFT_OUT ->
                    amount?.let { AgentItemCut(field, it, leftOut = true) }
                else -> null
            }
        }.take(MAX_AGENT_ITEM_CUTS)
        .toList()
