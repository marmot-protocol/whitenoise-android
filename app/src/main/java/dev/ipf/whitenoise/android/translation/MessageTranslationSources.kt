package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember

/**
 * Every part of a message that can be translated now: its typed [text], then the finished [transcripts] its bubble
 * shows, keyed by attachment. Each part is requested and cached on its own under the message's revision and rules,
 * while Translate and the side toggle act on all of them. A transcript missing here is hidden or not finished, so
 * its translation is not shown either.
 */
@Composable
internal fun rememberMessageTranslationSources(
    messageId: String,
    text: String,
    account: String?,
    group: String,
    automaticEligible: Boolean,
    sourceRevision: String = "",
    incomingRecordedAt: ULong? = null,
    transcripts: Map<String, String> = emptyMap(),
): List<TranslationSource> {
    // Without a caption the transcripts alone speak for the message, so its missing text retires no reply language.
    val body =
        if (text.isNotBlank() || transcripts.isEmpty()) {
            rememberMessageTranslationSource(
                messageId = messageId,
                text = text,
                account = account,
                group = group,
                automaticEligible = automaticEligible,
                sourceRevision = sourceRevision,
                incomingRecordedAt = incomingRecordedAt,
            )
        } else {
            null
        }
    val spoken =
        transcripts.map { (recording, transcript) ->
            key(recording) {
                rememberMessageTranslationSource(
                    messageId = messageId,
                    text = transcript,
                    account = account,
                    group = group,
                    automaticEligible = automaticEligible,
                    sourceRevision = sourceRevision,
                    incomingRecordedAt = incomingRecordedAt,
                    recording = recording,
                )
            }
        }
    val sources = (listOf(body) + spoken).filterNotNull()
    return remember(sources) { sources }
}
