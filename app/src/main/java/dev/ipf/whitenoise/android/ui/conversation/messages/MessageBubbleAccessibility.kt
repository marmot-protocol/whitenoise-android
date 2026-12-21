package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.emojiPlainLabel

/*
 * Outside batch and text selection a message row is one screen-reader stop (#3603). Android maps a
 * merging node to the platform merge: the reader speaks the row's descendants in order, but offers
 * only the row's own actions. So the nested sender, quote, footer and reaction controls become
 * plain readable text, and every action they or the body text carried is published on the row.
 */

/** One entry in a message row's screen-reader actions; unavailable entries are left out. */
internal class MessageRowAction(
    val label: String,
    private val isAvailable: () -> Boolean,
    val perform: () -> Unit,
) {
    /** Fixed availability for actions unrelated to the live attachment source. */
    constructor(label: String, available: Boolean, perform: () -> Unit) : this(label, { available }, perform)

    val available: Boolean get() = isAvailable()
}

/** A text action forwarded to its row. Actions with the same [key] do the same thing, such as copy one address. */
internal class ForwardedTextAction(
    val action: CustomAccessibilityAction,
    val key: String,
)

/**
 * Row actions in menu order, followed by the actions forwarded from the message text. Compose refuses a node
 * with 32 or more custom actions by throwing while an accessibility service reads it, and a long message
 * can forward many link actions, so the list stops at [MAX_ROW_CUSTOM_ACTIONS]. Forwarded actions with the
 * same key collapse into the first, so an address linked from several paragraphs is copied by one action and
 * every paragraph's chooser becomes one. The row's own actions come first, then the forwarded [leading]
 * read-aloud actions, so the message's chooser survives the cap however many links register before it.
 * Paragraphs number repeated copy-link labels only among themselves, so different addresses that share a
 * label across paragraphs are numbered again here rather than dropped.
 */
internal fun messageRowCustomActions(
    actions: List<MessageRowAction>,
    forwarded: List<ForwardedTextAction>,
    leading: Set<String>,
): List<CustomAccessibilityAction> {
    val own =
        actions
            .filter(MessageRowAction::available)
            .map { action ->
                CustomAccessibilityAction(action.label) {
                    action.perform()
                    true
                }
            }
    val taken = own.mapTo(mutableSetOf(), CustomAccessibilityAction::label)
    val text =
        forwarded
            .distinctBy(ForwardedTextAction::key)
            .map(ForwardedTextAction::action)
            .filter { it.label !in taken }
    val readAloud = text.filter { it.label in leading }.distinctBy(CustomAccessibilityAction::label)
    readAloud.mapTo(taken, CustomAccessibilityAction::label)
    val others =
        text
            .filter { it.label !in leading }
            .map { action ->
                var label = action.label
                var copy = 1
                while (!taken.add(label)) {
                    copy += 1
                    label = "${action.label} ($copy)"
                }
                if (label == action.label) action else CustomAccessibilityAction(label, action.action)
            }
    return (own + readAloud + others).take(MAX_ROW_CUSTOM_ACTIONS)
}

/** Below Compose's limit of 32 custom actions per accessibility node. */
internal const val MAX_ROW_CUSTOM_ACTIONS = 31

/**
 * Replaces a nested control's semantics while the merged row owns its action. [label] stays as plain
 * text, so the row reads it in place; [description] labels a control that shows no words, such as
 * the reaction pills.
 */
internal fun Modifier.messageRowChrome(
    rowOwnsSemantics: Boolean,
    label: String? = null,
    description: String? = null,
): Modifier =
    if (rowOwnsSemantics) {
        clearAndSetSemantics {
            label?.takeIf(String::isNotBlank)?.let { text = AnnotatedString(it) }
            description?.takeIf(String::isNotBlank)?.let { contentDescription = it }
        }
    } else {
        this
    }

/**
 * The tappable "edited" footer label. Touch opens the edit history; for the screen reader it stays
 * text in the row summary, and the row offers Edit history. Batch selection covers the row with its
 * own tap layer and text selection drops [onClick], so the label is never a separate action there either.
 */
@Composable
internal fun Modifier.editedLabelTarget(
    label: String,
    onClick: ((Rect?) -> Unit)?,
): Modifier {
    if (onClick == null) return this
    val (sourceModifier, click) = rememberMeasuredControlClick(onClick)
    return then(sourceModifier).clearAndSetSemantics { text = AnnotatedString(label) }.clickable(onClick = click)
}

/** Spoken summary of a reaction row, one entry per emoji with its count. */
@Composable
internal fun messageReactionSummaryDescription(tallies: List<ReactionTally>): String =
    tallies
        .map { tally ->
            pluralStringResource(R.plurals.reaction_count, tally.count, emojiPlainLabel(tally.emoji), tally.count)
        }.joinToString(", ")

/**
 * Text actions (read aloud from a sentence, copy a link) live on each rendered text leaf, which is
 * not focusable inside a merged row. Leaves register their labels here and the row republishes
 * them; each forwarded action runs the leaf's current action when performed.
 */
@Stable
internal class MessageRowTextActions {
    private class Leaf(
        val owner: Any,
        val labels: List<String>,
        val keys: List<String>,
        val perform: (Int) -> Boolean,
    )

    private val leaves = mutableStateListOf<Leaf>()

    /** Forwarded actions with their keys, in leaf registration order, which follows the rendered text order. */
    val forwarded: List<ForwardedTextAction>
        get() =
            leaves.flatMap { leaf ->
                leaf.labels.mapIndexed { index, label ->
                    ForwardedTextAction(CustomAccessibilityAction(label) { leaf.perform(index) }, leaf.keys[index])
                }
            }

    /** Forwarded actions in leaf registration order, which follows the rendered text order. */
    val actions: List<CustomAccessibilityAction>
        get() = forwarded.map(ForwardedTextAction::action)

    /** Registers or replaces [owner]'s [labels], each with its key in [keys]; an empty list registers nothing. */
    internal fun update(
        owner: Any,
        labels: List<String>,
        keys: List<String> = labels,
        perform: (Int) -> Boolean,
    ) {
        require(keys.size == labels.size) { "Each forwarded label needs one key" }
        val index = leaves.indexOfFirst { it.owner === owner }
        when {
            index < 0 && labels.isEmpty() -> Unit
            index < 0 -> leaves += Leaf(owner, labels, keys, perform)
            leaves[index].labels != labels || leaves[index].keys != keys ->
                leaves[index] = Leaf(owner, labels, keys, perform)
        }
    }

    internal fun remove(owner: Any) {
        leaves.removeAll { it.owner === owner }
    }
}

/** The text-action registry of the message row being composed, absent outside a timeline row. */
internal val LocalMessageRowTextActions = staticCompositionLocalOf<MessageRowTextActions?> { null }

/**
 * Publishes a text leaf's actions to its row; writes only when the labels or keys change. [keys] names what each
 * action does, one per action, so the row keeps one action for the same address linked from several leaves.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ForwardTextActionsToMessageRow(
    actions: List<CustomAccessibilityAction>,
    keys: List<String> = actions.map(CustomAccessibilityAction::label),
) {
    val registry = LocalMessageRowTextActions.current ?: return
    // Leaving this branch when actions become empty triggers DisposableEffect.onDispose to remove the owner,
    // while leaves with no custom actions skip remember, DisposableEffect, and SideEffect entirely.
    if (actions.isNotEmpty()) {
        val owner = remember { Any() }
        val latest = rememberUpdatedState(actions)
        val labels = actions.map(CustomAccessibilityAction::label)
        DisposableEffect(registry, owner) {
            onDispose { registry.remove(owner) }
        }
        SideEffect {
            registry.update(owner, labels, keys) { index ->
                latest.value
                    .getOrNull(index)
                    ?.action
                    ?.invoke() == true
            }
        }
    }
}
