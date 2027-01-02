package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import java.text.BreakIterator
import java.util.Locale

internal const val DICTATION_DRAFT_WRITE_ATTEMPTS = 2

/** One logical recording owns only the draft write it installed, never later editor changes. */
internal class ConversationDictationDraftRecovery(
    private val read: (ConversationDictationTarget) -> ConversationDictationDraftSnapshot?,
    private val write: (ConversationDictationTarget, Long, TextFieldValue) -> Long?,
) {
    private data class Receipt(
        val session: Long,
        val target: ConversationDictationTarget,
        val transcript: String,
        val draft: ConversationDictationDraftSnapshot,
        val sendEligible: Boolean,
        val base: TextFieldValue,
        val baseTranscript: String = "",
        val appendOnly: Boolean = false,
        val appendPayload: Boolean = false,
        val emptiedRevision: Long? = null,
        val recoveryUnavailable: Boolean = false,
        // A transcript already handed to Send must never become part of another outgoing payload.
        val submitted: Boolean = false,
    )

    private var receipt: Receipt? = null

    /** Whether the host refused the last write, as it does while the app is locked. */
    var writeRefused = false
        private set

    private data class DeferredRestoration(
        val session: Long,
        val target: ConversationDictationTarget,
        val options: Options,
    )

    private var deferredRestoration: DeferredRestoration? = null

    fun reset() {
        receipt = null
        deferredRestoration = null
    }

    fun owns(
        session: Long,
        target: ConversationDictationTarget,
    ): Boolean = receipt?.let { it.session == session && it.target == target } == true

    /** Keeps ownership of the same draft when the message that was being replied to disappears. */
    fun withoutReply(
        session: Long,
        target: ConversationDictationTarget,
    ): ConversationDictationTarget {
        val draft = target.withoutReply()
        receipt?.takeIf { it.session == session && it.target == target }?.let {
            receipt = it.copy(target = draft, sendEligible = false)
        }
        deferredRestoration?.takeIf { it.session == session && it.target == target }?.let {
            deferredRestoration = it.copy(target = draft)
        }
        return draft
    }

    /** Recovery requires a verified save; Retry may inspect historical ownership before checking again. */
    fun hasSavedTranscript(
        session: Long,
        target: ConversationDictationTarget,
        transcript: String?,
        requireVerifiedRecovery: Boolean = true,
    ): Boolean =
        !transcript.isNullOrBlank() &&
            receipt?.let {
                it.session == session &&
                    it.target == target &&
                    it.transcript == transcript.trim() &&
                    it.emptiedRevision == null &&
                    (!requireVerifiedRecovery || !it.recoveryUnavailable)
            } == true

    /** A copied edit already contains this session's saved prefix. Retry may only append the remaining speech. */
    fun carryCopiedPrefix(
        session: Long,
        edit: ConversationDictationTarget,
        draft: ConversationDictationTarget,
    ) {
        val saved = receipt ?: return
        if (!owns(session, edit) || saved.emptiedRevision != null || saved.submitted) return
        receipt =
            saved.copy(
                target = draft,
                draft = ConversationDictationDraftSnapshot(draft.capturedDraft, draft.capturedDraftRevision),
                sendEligible = false,
                base = draft.capturedDraft,
                baseTranscript = saved.transcript,
                appendOnly = true,
                appendPayload = false,
            )
    }

    /** Tracks only the clear or restoration actually performed by this session's dispatch. */
    fun updateDispatch(
        session: Long,
        target: ConversationDictationTarget,
        clearedRevision: Long? = null,
        restoredRevision: Long? = null,
    ) {
        val saved = receipt?.takeIf { it.session == session && it.target == target } ?: return
        if (clearedRevision != null) {
            receipt = saved.copy(emptiedRevision = clearedRevision)
        } else if (restoredRevision != null) {
            receipt =
                saved.copy(
                    draft = saved.draft.copy(revision = restoredRevision),
                    emptiedRevision = null,
                    recoveryUnavailable = false,
                )
        }
    }

    /** Submitted text remains represented even after its composer was cleared or subsequently edited. */
    fun consumeSubmittedTranscript(
        session: Long,
        target: ConversationDictationTarget,
        transcript: String,
    ) {
        deferredRestoration = null
        val current = runCatching { read(target) }.getOrNull()
        val snapshot = current ?: ConversationDictationDraftSnapshot(TextFieldValue(""), Long.MIN_VALUE)
        receipt =
            Receipt(
                session = session,
                target = target,
                transcript = transcript.trim(),
                draft = snapshot,
                sendEligible = false,
                base = snapshot.value,
                baseTranscript = transcript.trim(),
                appendOnly = true,
                recoveryUnavailable = current == null,
                submitted = true,
            )
    }

    data class Options(
        val restoreCapturedPrefix: Boolean = false,
        val ownedEmptyRevision: Long? = null,
    ) {
        val restoresOwnedPrefix: Boolean
            get() = restoreCapturedPrefix && ownedEmptyRevision != null
    }

    private data class Insertion(
        val base: TextFieldValue,
        val prefixLength: Int,
        val baseTranscript: String,
        val appendOnly: Boolean,
        val appendPayload: Boolean,
    ) {
        /** Preserve the draft's existing words while inserting only the unrepresented part of the recording. */
        fun applyTo(
            target: ConversationDictationTarget,
            text: String,
        ): TextFieldValue {
            val delta = text.drop(prefixLength).trim()
            return when {
                appendPayload -> {
                    val originalPayload =
                        (
                            mergeConversationDictationTranscript(target.capturedDraft, target.capturedDraft, text)
                                as? ConversationDictationMerge.Applied
                        )?.value
                            ?: appendConversationDictationTranscript(target.capturedDraft, text)
                    appendConversationDictationTranscript(base, originalPayload.text)
                }
                appendOnly -> appendConversationDictationTranscript(base, delta)
                else ->
                    when (val merged = mergeConversationDictationTranscript(target.capturedDraft, base, delta)) {
                        is ConversationDictationMerge.Applied -> merged.value
                        ConversationDictationMerge.NeedsAppendFallback ->
                            appendConversationDictationTranscript(base, delta)
                    }
            }
        }
    }

    enum class Result(
        val draftRecovered: Boolean,
    ) {
        Written(true),
        AlreadyPresent(true),
        Superseded(false),
        Unavailable(false),
    }

    /** Distinguishes a new accepted draft write from an unchanged, verified receipt. */
    fun recoverWithResult(
        session: Long,
        target: ConversationDictationTarget,
        transcript: String,
        options: Options = Options(),
    ): Result {
        val text = transcript.trim()
        if (text.isEmpty()) return Result.Unavailable
        if (deferredRestoration?.let { it.session != session || it.target != target } == true) {
            deferredRestoration = null
        }
        if (options.restoresOwnedPrefix) {
            deferredRestoration = DeferredRestoration(session, target, options)
        }
        // A temporarily unavailable host write must not erase the clear's restoration fence.
        val pending = deferredRestoration?.takeIf { it.session == session && it.target == target }
        val effectiveOptions = pending?.options ?: options
        var result = RecoveryAttempt.Retry
        repeat(DICTATION_DRAFT_WRITE_ATTEMPTS) {
            if (result == RecoveryAttempt.Retry) result = recoverAttempt(session, target, text, effectiveOptions)
        }
        writeRefused = result == RecoveryAttempt.Retry
        val outcome = result.toResult()
        if (outcome != Result.Unavailable && pending != null) deferredRestoration = null
        // Preserve historical ownership through failed reads, while protecting uncertain recovery.
        receipt?.takeIf { owns(session, target) && it.transcript == text }?.let {
            receipt = it.copy(recoveryUnavailable = outcome == Result.Unavailable)
        }
        return outcome
    }

    private enum class RecoveryAttempt {
        Written,
        AlreadyPresent,
        Superseded,
        Retry,
        Unavailable,
        ;

        fun toResult(): Result =
            when (this) {
                Written -> Result.Written
                AlreadyPresent -> Result.AlreadyPresent
                Superseded -> Result.Superseded
                else -> Result.Unavailable
            }
    }

    private data class RecoveryWrite(
        val previous: Receipt?,
        val current: ConversationDictationDraftSnapshot,
        val insertion: Insertion,
        val value: TextFieldValue,
        val revision: Long,
    ) {
        fun receipt(
            session: Long,
            target: ConversationDictationTarget,
            text: String,
            options: Options,
        ): Receipt {
            val originalUnchanged =
                sameDictationRecoveryDraft(
                    ConversationDictationDraftSnapshot(target.capturedDraft, target.capturedDraftRevision),
                    current,
                )
            val ownsEmpty =
                (previous?.emptiedRevision ?: options.ownedEmptyRevision) == current.revision &&
                    current.value.text.isEmpty()
            val sendEligible =
                if (previous == null) {
                    originalUnchanged || ownsEmpty
                } else {
                    (sameDictationRecoveryDraft(previous.draft, current) || ownsEmpty) && previous.sendEligible
                }
            return Receipt(
                session,
                target,
                text,
                ConversationDictationDraftSnapshot(value, revision),
                sendEligible,
                insertion.base,
                insertion.baseTranscript,
                insertion.appendOnly,
                insertion.appendPayload,
                submitted = previous?.submitted == true,
            )
        }
    }

    /** Plans one recovery write, or none when the text is already there or its target cannot be read. */
    private fun recoverAttempt(
        session: Long,
        target: ConversationDictationTarget,
        text: String,
        options: Options,
    ): RecoveryAttempt =
        run {
            val previous = receipt?.takeIf { it.session == session && it.target == target }
            val current =
                runCatching { read(target) }.getOrNull()
                    ?: return@run RecoveryAttempt.Unavailable
            if (previous?.transcript == text && previous.emptiedRevision == null && !options.restoreCapturedPrefix) {
                return@run if (sameDictationRecoveryDraft(previous.draft, current)) {
                    RecoveryAttempt.AlreadyPresent
                } else {
                    RecoveryAttempt.Superseded
                }
            }
            val insertion = planInsertion(previous, current, text, options) ?: return@run RecoveryAttempt.Unavailable
            val value = insertion.applyTo(target, text)
            val revision =
                runCatching { write(target, current.revision, value) }.getOrNull()
                    ?: return@run RecoveryAttempt.Retry
            receipt =
                RecoveryWrite(previous, current, insertion, value, revision)
                    .receipt(session, target, text, options)
            RecoveryAttempt.Written
        }

    private fun planInsertion(
        previous: Receipt?,
        current: ConversationDictationDraftSnapshot,
        text: String,
        options: Options,
    ): Insertion? =
        if (previous != null && sameDictationRecoveryDraft(previous.draft, current)) {
            dictationRecoveryRepresentedPrefixLength(previous.baseTranscript, text)?.let { prefixLength ->
                Insertion(
                    previous.base,
                    prefixLength,
                    previous.baseTranscript,
                    previous.appendOnly,
                    previous.appendPayload,
                )
            }
        } else {
            val restoringPayload = previous?.emptiedRevision != null || options.restoreCapturedPrefix
            val represented = previous?.transcript?.takeIf { !restoringPayload }.orEmpty()
            // A rewrite already mixed with editor changes remains retained, never appended twice.
            dictationRecoveryRepresentedPrefixLength(represented, text)?.let { prefixLength ->
                Insertion(current.value, prefixLength, represented, previous != null, restoringPayload)
            }
        }

    /**
     * A recovered draft is an admission fence. Retry Send requires the unedited draft this recovery wrote.
     * A Send finishing the recording ([honorEdits]) instead takes the composer with every editor change
     * made while speaking, unless part of this transcript was already submitted.
     */
    fun sendTarget(
        session: Long,
        target: ConversationDictationTarget,
        honorEdits: Boolean = false,
    ): ConversationDictationTarget? {
        val saved = receipt?.takeIf { it.session == session && it.target == target }
        return if (saved == null) {
            target
        } else {
            val current = runCatching { read(target) }.getOrNull()
            val eligible =
                if (honorEdits) {
                    // An unrestored dispatch clear means the earlier payload's fate is still open.
                    !saved.submitted && saved.emptiedRevision == null && !saved.recoveryUnavailable
                } else {
                    saved.sendEligible && current != null && sameDictationRecoveryDraft(saved.draft, current)
                }
            if (eligible && current != null) {
                target.copy(capturedDraft = current.value, capturedDraftRevision = current.revision)
            } else {
                null
            }
        }
    }
}

/** The base's entire represented transcript must survive before any suffix can be appended. */
private fun dictationRecoveryRepresentedPrefixLength(
    previous: String,
    current: String,
): Int? {
    val before = dictationRecoveryWords(previous)
    val after = dictationRecoveryWords(current)
    val represented =
        before.isNotEmpty() &&
            after.size >= before.size &&
            before.indices.all { before[it].first == after[it].first }
    return when {
        previous.isEmpty() -> 0
        represented -> after.getOrNull(before.size)?.second ?: current.length
        else -> null
    }
}

private fun dictationRecoveryWords(text: String): List<Pair<String, Int>> {
    val boundaries = BreakIterator.getWordInstance(Locale.ROOT)
    boundaries.setText(text)
    val result = mutableListOf<Pair<String, Int>>()
    var start = boundaries.first()
    var end = boundaries.next()
    while (end != BreakIterator.DONE) {
        val word = text.substring(start, end)
        if (word.any(Char::isLetterOrDigit)) result += word.lowercase(Locale.ROOT) to start
        start = end
        end = boundaries.next()
    }
    return result
}

private fun sameDictationRecoveryDraft(
    a: ConversationDictationDraftSnapshot,
    b: ConversationDictationDraftSnapshot,
): Boolean = a.revision == b.revision && a.value.text == b.value.text

/** Boolean callers require current ownership, even when the transcript was saved before an edit. */
internal fun ConversationDictationDraftRecovery.recover(
    session: Long,
    target: ConversationDictationTarget,
    transcript: String,
    options: ConversationDictationDraftRecovery.Options = ConversationDictationDraftRecovery.Options(),
): Boolean = recoverWithResult(session, target, transcript, options).draftRecovered

/** Host refusal provenance is distinct from an unlocked conditional-write conflict. */
internal sealed interface ConversationDictationDraftWrite {
    data class Written(
        val revision: Long,
    ) : ConversationDictationDraftWrite

    data object DeferredByHost : ConversationDictationDraftWrite

    data object Refused : ConversationDictationDraftWrite
}
