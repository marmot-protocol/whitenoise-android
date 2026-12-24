package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.agent.AgentRequest

/**
 * Whether a private key sits in text the person typed for an agent: a session setting, an answer to a question that
 * did not ask for a secret, or the plain words every member reads. An answer to a secret question may hold a key: the
 * question card confirms it with the person first, and it goes only to a chat of the viewer and the asking agent.
 */
internal fun AgentRequest.containsAccidentalSecret(): Boolean {
    val typed =
        when (this) {
            is AgentRequest.Questions ->
                answers.filterNot { it.questionId in secretQuestionIds }.mapNotNull { it.text } + words
            is AgentRequest.Set -> listOf(value, words)
            else -> emptyList()
        }
    return typed.any { OutgoingSecretDetector.detect(it) != null }
}
