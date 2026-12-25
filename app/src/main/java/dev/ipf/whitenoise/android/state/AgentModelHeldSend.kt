package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The exact recipients and model choices found for an outgoing composer prompt. */
internal data class AgentModelPromptChoices(
    val mentions: Set<String>,
    val models: List<AgentModelChange>,
) {
    fun matches(other: AgentModelPromptChoices): Boolean =
        mentions == other.mentions &&
            models.size == other.models.size &&
            models.all { model -> other.models.any(model::samePromptChoice) }
}

/** The prompt a person tried to send plus a check on its live composer ownership. */
internal data class HeldAgentModelPrompt(
    val outgoing: String,
    val choices: AgentModelPromptChoices,
    val composer: Any,
    val isCurrent: () -> Boolean,
) {
    /**
     * True while releasing this Send would send it: [composer] would go out with the same [outgoing] text to the same
     * recipients and model choices as [draft], and its draft, reply, attachments and dictation still own it. The
     * recovery label, [AgentModelHeldSend.release] and [AgentModelHeldSend.take] all reach it through one check.
     */
    fun sendsAs(
        composer: Any,
        outgoing: String,
        draft: AgentModelPromptChoices,
    ): Boolean = this.composer === composer && this.outgoing == outgoing && choices.matches(draft) && isCurrent()
}

/**
 * What a composer would send now: its text, which only the composer knows once translation applies, and its draft's
 * recipients and model choices. A null text or choices sends nothing.
 */
private data class ComposerOutgoing(
    val composer: Any,
    val text: String?,
    val choices: AgentModelPromptChoices?,
)

/** Lets a model recovery resume the exact send that choice held, once. */
@Stable
internal class AgentModelHeldSend {
    // Snapshot state, so the model notice can say whether its recovery sends as soon as a Send is held or cleared.
    private var held by mutableStateOf<HeldAgentModelPrompt?>(null)

    // What the composer would send now, published after each composition so the label compares what [take] compares.
    private var published by mutableStateOf<ComposerOutgoing?>(null)

    // Every field is snapshot state, so nothing the label, a release or a claim reads changes unseen.
    private var released by mutableStateOf(false)
    private var attempt by mutableLongStateOf(0L)

    /** Counts releases, so the composer sends the held draft once for each. */
    var releases by mutableLongStateOf(0L)
        private set

    /** Replaces any older Send with the result of this attempt. */
    fun hold(prompt: HeldAgentModelPrompt?) {
        attempt += 1L
        held = prompt
        released = false
    }

    /** A refusal after native reads can hold only the newest Send and only while its composer still owns it. */
    fun captureRefusal(
        outgoing: String,
        composer: Any,
        ownsSend: () -> Boolean,
    ): (AgentModelPromptChoices) -> Unit {
        val currentAttempt = attempt
        return { choices ->
            if (attempt == currentAttempt && choices.models.isNotEmpty() && ownsSend()) {
                hold(HeldAgentModelPrompt(outgoing, choices, composer, ownsSend))
            }
        }
    }

    /**
     * Publishes the [text] [composer] would send now, or null while it has none, such as during a pending translation,
     * and its draft's [choices], or null when the draft is not this composer's. Its model check calls this after each
     * composition.
     */
    fun showOutgoing(
        composer: Any,
        text: String?,
        choices: AgentModelPromptChoices?,
    ) {
        published = ComposerOutgoing(composer, text, choices)
    }

    /**
     * True when a Send is held for [change] in [composer] and releasing it would send it now, by the same [goesOut]
     * check [release] and [take] make, so the recovery can say it sends.
     */
    fun sends(
        change: AgentModelChange,
        composer: Any,
    ): Boolean {
        val prompt = held?.takeIf { it.composer === composer && it.choices.models.any(change::samePromptChoice) }
        val now = published?.takeIf { it.composer === composer }
        return prompt != null && goesOut(prompt, now?.text, now?.choices)
    }

    /**
     * Releases a matching prompt after the person accepted this specific model replacement. A Send that would not go
     * out now, the case where the recovery said "Use", is dropped, so it can never send later on its own.
     */
    fun release(
        change: AgentModelChange,
        replacement: AgentModelChange,
    ) {
        val prompt = held?.takeIf { it.choices.models.any(change::samePromptChoice) } ?: return
        val now = published?.takeIf { it.composer === prompt.composer }
        if (!goesOut(prompt, now?.text, now?.choices)) {
            hold(null)
            return
        }
        val models = prompt.choices.models.map { if (change.samePromptChoice(it)) replacement else it }
        held = prompt.copy(choices = prompt.choices.copy(models = models))
        released = true
        releases += 1L
    }

    /**
     * Claims a release for this exact outgoing text, recipient set and model selection. A null [outgoing] means the
     * composer has nothing it would send now, so the release is dropped.
     */
    fun take(
        outgoing: String?,
        choices: AgentModelPromptChoices?,
        composer: Any,
    ): HeldAgentModelPrompt? {
        if (!released || choices == null) return null
        val prompt = held
        hold(null)
        return prompt?.takeIf { it.composer === composer && goesOut(it, outgoing, choices) }
    }

    /**
     * The one check behind the label, [release] and [take]: [prompt] goes out now with [text] to [choices], by
     * [HeldAgentModelPrompt.sendsAs]. A missing text or choices sends nothing.
     */
    private fun goesOut(
        prompt: HeldAgentModelPrompt,
        text: String?,
        choices: AgentModelPromptChoices?,
    ): Boolean = text != null && choices != null && prompt.sendsAs(prompt.composer, text, choices)

    /** A closed composer cannot release a stale send or keep its draft and shelf alive. */
    fun clearComposer(composer: Any) {
        if (held?.composer === composer) hold(null)
        if (published?.composer === composer) published = null
    }

    /** Finishing one choice cannot clear a send held for another agent. */
    fun clear(change: AgentModelChange) {
        if (held?.choices?.models?.any(change::samePromptChoice) == true) hold(null)
    }
}
