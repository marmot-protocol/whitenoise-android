package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow

/**
 * Every part of a message that can be translated now: its typed [text], then the finished [transcripts] its bubble
 * shows, keyed by attachment. Each part is requested and cached on its own under the message's revision and rules,
 * while Translate and the side toggle act on all of them. A transcript missing here is hidden or not finished, so
 * its translation is not shown either. Parts beyond what the conversation keeps stay in their own language.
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
                sourceRevision = sourceRevision,
                incomingRecordedAt = incomingRecordedAt,
            )
        } else {
            null
        }
    val spoken =
        transcripts.entries.take(MAX_RENDITIONS - listOfNotNull(body).size).map { (recording, transcript) ->
            key(recording) {
                rememberMessageTranslationSource(
                    messageId = messageId,
                    text = transcript,
                    account = account,
                    group = group,
                    sourceRevision = sourceRevision,
                    incomingRecordedAt = incomingRecordedAt,
                    recording = recording,
                )
            }
        }
    val sources = (listOf(body) + spoken).filterNotNull().let { parts -> remember(parts) { parts } }
    if (automaticEligible) AutomaticTranslationEffect(sources)
    return sources
}

/**
 * Translates [parts] on their own while the chat asks for it. A message requests them together, because the session
 * starts them only when it has room for all of them.
 */
@Composable
@Suppress("FunctionNaming")
private fun AutomaticTranslationEffect(parts: List<TranslationSource>) {
    val session = LocalConversationTranslation.current ?: return
    val choice = session.incoming
    if (parts.isEmpty() || !choice.enabled) return
    // Session epoch, failure and capacity are watched inside the effect rather than keyed in composition: every
    // bubble runs this, and one source's removal would otherwise recompose every visible message.
    LaunchedEffect(parts, session, choice) {
        if (!OfflineTranslatorLanguageCatalog.supportsTarget(choice.target.orEmpty())) return@LaunchedEffect
        snapshotFlow { Triple(session.epoch, session.failure, session.capacityRevision) }.collect {
            session.requestAutomatic(parts)
        }
    }
}
