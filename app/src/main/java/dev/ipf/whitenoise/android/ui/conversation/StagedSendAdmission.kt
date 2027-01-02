package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.StagedSendHandover
import kotlinx.coroutines.sync.Mutex

/** Carries the pre-transform composer caption, captured route guard, late-draft cleanup ownership and handover. */
internal data class StagedSendAdmission(
    val draftCaption: String? = null,
    val canQueue: () -> Boolean = { true },
    val canClearLateDraft: () -> Boolean = { true },
    val handover: StagedSendHandover = StagedSendHandover(),
    /** The person edited this caption to go out as it is, so its ends are not trimmed. */
    val exactCaption: Boolean = false,
    /** The draft as Send was tapped, or null for a send that starts without waiting. */
    val tappedDraft: DraftSendClearToken? = null,
    val detached: Boolean = false,
    /** The originating shelf serializes photo commits with the caption read and the collection journal write. */
    val photoCommitMutex: Mutex? = null,
) {
    /** A detached reply must have its original chat guard before claiming the handover. */
    fun matchesReply(
        currentVersion: Long,
        expectedVersion: Long,
    ): Boolean = currentVersion == expectedVersion && (!detached || handover.detachedReply != null)

    /** What this send publishes for [caption]. */
    fun publishedCaption(caption: String): String = if (exactCaption) caption else caption.trim()
}
