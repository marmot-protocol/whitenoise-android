package dev.ipf.whitenoise.android.core.agent

import dev.ipf.marmotkit.AppMessageRecordFfi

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

/** Every `cut` and `left_out` mark on this record except `output` and `diffs`, in tag order. */
internal fun AppMessageRecordFfi.otherCuts(): List<AgentItemCut> =
    tags.mapNotNull { tag ->
        val values = tag.values
        val amount = values.getOrNull(CUT_AMOUNT_INDEX)?.toLongOrNull()
        when {
            values.firstOrNull() == "cut" && values.size >= CUT_VALUE_COUNT && values[1] !in HANDLED_CUT_FIELDS ->
                amount?.let { AgentItemCut(values[1], it) }
            values.firstOrNull() == "left_out" && values.size >= CUT_VALUE_COUNT && values[1] !in UNNAMED_LEFT_OUT ->
                amount?.let { AgentItemCut(values[1], it, leftOut = true) }
            else -> null
        }
    }
