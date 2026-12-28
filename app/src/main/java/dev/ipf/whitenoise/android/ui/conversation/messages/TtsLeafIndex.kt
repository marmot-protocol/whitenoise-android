package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage

/** Every rendered leaf this source leaf belongs to, see [belongsToRenderedLeaf]: itself and each parent path. */
internal fun String.renderedLeafIds(): List<String> = indices.filter { this[it] == '/' }.map { substring(0, it) } + this

/**
 * Finds the sentences each rendered leaf offers in one pass over the document, instead of searching every sentence
 * again for each leaf (#5955). A sentence belongs to the leaves where it is the first to cover one of its sources,
 * the same owner a tap on that text seeks to.
 */
internal fun PreparedSpeechMessage.sentencesByRenderedLeaf(): Map<String, List<PreparedSentence>> {
    val sourcesBySentence =
        sentences.map { sentence ->
            val sources = sentence.utterance.originRuns.flatMap { it.sources }
            sentence to sources.groupBy { it.leafId }
        }
    val sentencesBySourceLeaf = HashMap<String, MutableList<PreparedSentence>>()
    for ((sentence, sources) in sourcesBySentence) {
        sources.keys.forEach { sentencesBySourceLeaf.getOrPut(it, ::mutableListOf).add(sentence) }
    }
    // Ownership depends only on the sentences that share the source leaf, so each leaf is asked on its own.
    val messageBySourceLeaf = sentencesBySourceLeaf.mapValues { (_, shared) -> copy(sentences = shared) }
    val owned = HashMap<String, MutableList<PreparedSentence>>()
    for ((sentence, sources) in sourcesBySentence) {
        sources
            .filter { (leafId, spans) ->
                val leafMessage = messageBySourceLeaf.getValue(leafId)
                spans.any { leafMessage.canonicalSentenceIdForSource(leafId, it.start) == sentence.sentenceId }
            }.keys
            .flatMapTo(LinkedHashSet()) { it.renderedLeafIds() }
            .forEach { owned.getOrPut(it, ::mutableListOf).add(sentence) }
    }
    return owned
}
