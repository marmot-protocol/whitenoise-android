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
)

/** Lets a model recovery resume the exact send that choice held, once. */
@Stable
internal class AgentModelHeldSend {
    // Snapshot state, so the model notice can say whether its recovery sends as soon as a Send is held or cleared.
    private var held by mutableStateOf<HeldAgentModelPrompt?>(null)
    private var released = false
    private var attempt = 0L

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
     * True when accepting a replacement for [change] would release a Send held for it while its composer, draft,
     * recipients and attachments still own that Send, so the recovery can name sending as its action.
     */
    fun sends(change: AgentModelChange): Boolean {
        val prompt = held?.takeIf { it.choices.models.any(change::samePromptChoice) } ?: return false
        return prompt.isCurrent()
    }

    /** Releases a matching prompt after the person accepted this specific model replacement. */
    fun release(
        change: AgentModelChange,
        replacement: AgentModelChange,
    ) {
        val prompt = held?.takeIf { it.choices.models.any(change::samePromptChoice) } ?: return
        if (!prompt.isCurrent()) {
            hold(null)
            return
        }
        val models = prompt.choices.models.map { if (change.samePromptChoice(it)) replacement else it }
        held = prompt.copy(choices = prompt.choices.copy(models = models))
        released = true
        releases += 1L
    }

    /** Claims a release for this exact outgoing text, recipient set and model selection. */
    fun take(
        outgoing: String,
        choices: AgentModelPromptChoices?,
        composer: Any,
    ): HeldAgentModelPrompt? {
        if (!released || choices == null) return null
        val prompt = held
        hold(null)
        return prompt?.takeIf {
            val sameDraft = it.composer === composer && it.outgoing == outgoing
            sameDraft && it.choices.matches(choices) && it.isCurrent()
        }
    }

    /** A closed composer cannot release a stale send or keep its draft and shelf alive. */
    fun clearComposer(composer: Any) {
        if (held?.composer === composer) hold(null)
    }

    /** Finishing one choice cannot clear a send held for another agent. */
    fun clear(change: AgentModelChange) {
        if (held?.choices?.models?.any(change::samePromptChoice) == true) hold(null)
    }
}
