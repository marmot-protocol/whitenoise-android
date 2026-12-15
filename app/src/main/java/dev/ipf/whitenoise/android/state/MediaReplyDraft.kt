package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale

/** The exact inserted revision, its staged attachment IDs, and the composer state it replaced. */
internal data class MediaReplyDraft(
    val revision: MessageDraftRevisionFfi,
    val previous: SelectedMessageDraftContentFfi?,
    val stagedAttachmentIds: List<String>,
)

/**
 * Stages a reply only into an empty slot or the exact media already selected by this composer.
 * The opaque revision is retained by the send: upload completion must never select a newer draft.
 * A conflicting draft is left intact so the caller can keep the recording and reply choice.
 */
internal fun MarmotInterface.stageMediaReply(
    account: String,
    group: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
): MediaReplyDraft? {
    val selected = selectedMessageDraft(account, group)
    val draft = selected.draft
    val matchedAttachmentIds = matchingReplyDraftAttachmentIds(account, selected, attachments)
    val emptySlot = draft == null || (draft.content.isBlank() && draft.mediaAttachments.isEmpty())
    // Sending trims the caption; whitespace retained by the composer does not represent a newer message.
    val conflictingContent = !emptySlot && (matchedAttachmentIds == null || draft.content.trim() != caption.orEmpty())
    val conflictingReply = draft?.replyToMessageIdHex != null && draft.replyToMessageIdHex != target
    if (conflictingContent || conflictingReply) return null
    val staged =
        attachments.mapIndexed { index, attachment ->
            MessageDraftAttachmentFfi(
                id =
                    matchedAttachmentIds?.get(index) ?: java.util.UUID
                        .randomUUID()
                        .toString(),
                fileName = attachment.fileName,
                mediaType = attachment.mediaType,
                plaintext = attachment.plaintextBytes,
                dim = attachment.dim,
                thumbhash = attachment.thumbhash,
                durationSeconds = null,
                waveformSamples = emptyList(),
            )
        }
    val revision = saveMessageDraftIfRevision(account, selected.revision, caption.orEmpty(), target, staged).revision
    return MediaReplyDraft(revision, draft, staged.map { it.id })
}

/** Restores only this abandoned staging revision, preserving any edit that superseded it. */
internal fun MarmotInterface.rollbackStagedMediaReply(
    account: String,
    staged: MediaReplyDraft,
) {
    val previous = staged.previous
    if (previous == null) {
        clearMessageDraftIfRevision(account, staged.revision)
    } else {
        val previousIds = previous.mediaAttachments.mapTo(HashSet()) { it.id }
        val retained = previous.mediaAttachments.map { MessageDraftAttachmentInputFfi.Retained(it.id) }
        val removed =
            staged.stagedAttachmentIds
                .distinct()
                .filterNot { it in previousIds }
                .map { MessageDraftAttachmentInputFfi.Removed(it) }
        saveMessageDraftInputsIfRevision(
            account,
            staged.revision,
            previous.content,
            previous.replyToMessageIdHex,
            retained + removed,
        )
    }
}

/** Gets the staged revision even when the caller cancels, so the admission guard can roll it back. */
internal suspend fun ConversationController.prepareQueuedMediaReply(
    account: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
): MediaReplyDraft? {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        runCatchingCancellable {
            appState.marmotIo { stageMediaReply(account, group.groupIdHex, target, caption, attachments) }
        }.getOrNull()
    }
}

/** What a queued send admits through: its reply staged in the composer draft, or none for a send that is no reply. */
internal class QueuedMediaSource(
    val reply: MediaReplyDraft?,
)

/**
 * Stages [target]'s reply into the composer draft when [stageReplyInDraft] is true and the send is a reply, then
 * commits the send's source. Voice notes and contact cards pass `stageReplyInDraft = false` so they never contend with
 * the composer draft (#4902). Returns null when the send may not be queued, having told the user when the draft held
 * something else.
 */
@Suppress("LongParameterList") // The reply's target, caption, picks, draft mode, and the caller's two owner checks.
internal suspend fun ConversationController.admitMediaSource(
    account: String,
    target: String?,
    caption: String?,
    attachments: List<PendingAttachment>,
    canQueue: () -> Boolean,
    beforeQueue: () -> Boolean,
    stageReplyInDraft: Boolean,
): QueuedMediaSource? {
    val reply =
        if (stageReplyInDraft) {
            target?.let { prepareQueuedMediaReply(account, it, caption, attachments) }
        } else {
            null
        }
    val replyStagingFailed = stageReplyInDraft && target != null && reply == null
    if (replyStagingFailed) appState.present(R.string.media_reply_draft_conflict)
    val committed = !replyStagingFailed && commitQueuedMediaSource(account, reply, canQueue, beforeQueue)
    return QueuedMediaSource(reply).takeIf { committed }
}

/** Rechecks the owner before retiring the source and rolls back this attempt's revision on any refusal. */
internal suspend fun ConversationController.commitQueuedMediaSource(
    account: String,
    reply: MediaReplyDraft?,
    canQueue: () -> Boolean,
    beforeQueue: () -> Boolean,
): Boolean {
    if (currentCoroutineContext().isActive && canQueueMediaForAccount(account, canQueue) && beforeQueue()) return true
    if (reply != null) {
        withContext(NonCancellable) {
            runCatchingCancellable { appState.marmotIo { rollbackStagedMediaReply(account, reply) } }
                .onFailure { appStateDebug(it) { "voice queue reply staging rollback failed" } }
        }
    }
    return false
}

/**
 * Maps each outgoing pick to a distinct native attachment using revision-bound bytes and metadata.
 * Picker staging order can differ from send order; consuming matches preserves duplicate occurrences.
 */
private fun MarmotInterface.matchingReplyDraftAttachmentIds(
    account: String,
    selected: SelectedMessageDraftFfi,
    attachments: List<PendingAttachment>,
): List<String>? {
    val descriptors = selected.draft?.mediaAttachments ?: return null
    // A reply holds its picks in memory, so a file-backed draft attachment is never one of them; MDK also
    // refuses to read one whole.
    val comparable = descriptors.none { it.fileBacked } && descriptors.size == attachments.size
    return if (comparable && descriptors.map { it.id }.distinct().size == descriptors.size) {
        val remaining = attachments.withIndex().toMutableList()
        val matches = arrayOfNulls<String>(attachments.size)
        descriptors.forEach { descriptor ->
            val bytes = messageDraftAttachmentIfRevision(account, selected.revision, descriptor.id)
            val index = remaining.indexOfFirst { descriptor.matches(it.value, bytes) }
            if (index >= 0) {
                val matched = remaining.removeAt(index)
                matches[matched.index] = descriptor.id
            }
        }
        matches.takeIf { it.all { id -> id != null } }?.filterNotNull()
    } else {
        null
    }
}

/** A same-name replacement or a metadata edit cannot be mistaken for a reordered original pick. */
private fun SelectedMessageDraftAttachmentFfi.matches(
    attachment: PendingAttachment,
    bytes: ByteArray?,
): Boolean {
    val sameMetadata =
        fileName == attachment.fileName && mediaType == attachment.mediaType && dim == attachment.dim
    return sameMetadata && thumbhash == attachment.thumbhash && bytes?.contentEquals(attachment.plaintextBytes) == true
}

/**
 * Wall clock for a notification reply's recovery boundary and send window. Production always reads the system
 * clock. A worker test steps it past the one-second window instead of waiting for the next real second per send.
 */
internal object NotificationReplySendClock {
    @Volatile
    @set:VisibleForTesting
    var nowMillis: () -> Long = System::currentTimeMillis
}

/** Invalidates transient picker metadata after an MDK install or removal. MDK owns the library. */
internal class EmojiSetLibrary {
    var revision by mutableIntStateOf(0)
        private set

    fun invalidate() {
        revision++
    }

    private val discovered = mutableSetOf<Pair<String, Int>>()

    /** Whether [account] completed a relay sync on runtime [generation], so opening the browser can skip it. */
    fun hasDiscovered(
        account: String,
        generation: Int,
    ): Boolean = (account to generation) in discovered

    /** Records a sync every relay answered. An incomplete or failed one is retried on the next open. */
    fun markDiscovered(
        account: String,
        generation: Int,
    ) {
        discovered += account to generation
    }
}

/** The first installed set wins a shortcode collision. Bundled and device-local emoji keep precedence. */
internal fun installedEmojiByCode(entries: List<InstalledCustomEmojiFfi>): Map<String, InstalledCustomEmojiFfi> =
    buildMap {
        entries.forEach { entry ->
            val code = ":${entry.shortcode}:"
            if (Nip30Emoji.isSendable(code) && code !in EmojiShortcodes.builtins) putIfAbsent(code, entry)
        }
    }

/** Reads the installed bytes and checks that the selected set did not change during resolution. */
internal suspend fun MarmotInterface.readInstalledEmojiArtwork(
    account: String,
    code: String,
    entry: InstalledCustomEmojiFfi,
): LocalEmojiArtwork {
    val asset = readInstalledCustomEmoji(account, entry.setCoordinate, entry.shortcode)
    check(asset.emoji.sha256 == entry.sha256) { "installed emoji changed during send" }
    val extension =
        EMOJI_MEDIA_TYPES.entries.firstOrNull { it.value == entry.mime }?.key
            ?: if (entry.mime == "image/apng") "png" else error("unsupported installed emoji media type")
    return LocalEmojiArtwork(code, "${entry.shortcode}.$extension", entry.mime, asset.bytes)
}

/**
 * Why a window command left the installed window where it was.
 *
 * MDK's window contract is that none of these carry detail the app can act on beyond deciding
 * whether to wait, retry or tell the reader — the newest installed replacement stays authoritative
 * either way. Keeping the reason lets a caller separate "ask again shortly" from "the engine did
 * not answer in time", which the page-shaped call's bare fallback could not.
 */
internal enum class ConversationWindowUnchangedReason {
    /** MDK is repairing read state and retrying accepted work; asking again shortly can succeed. */
    NOT_READY,

    /** The command did not complete before the window deadline. */
    TIMED_OUT,

    /** A newer replacement, a foreign generation or an out-of-window anchor overtook this command. */
    SUPERSEDED,

    /** The window is closed, or answered with an error the app cannot retry. */
    TERMINAL,

    /** No replacement has been installed yet, so there is no revision to quote. */
    NO_WINDOW,
}

/**
 * One window command's result: the page of a newer installed replacement, or why nothing moved.
 *
 * Every window command produces this shape — paging, anchoring, jumping and returning to the tail
 * all either install a newer replacement or leave the current one standing.
 */
internal sealed interface TimelinePageOutcome {
    /** The command succeeded; [page] was installed by its reply or the matching stream echo. */
    data class Advanced(
        val page: TimelinePageFfi,
    ) : TimelinePageOutcome

    /** Nothing was installed; [current] is what the handle still holds, null before any install. */
    data class Unchanged(
        val reason: ConversationWindowUnchangedReason,
        val current: TimelinePageFfi?,
        /** Revision quoted by the unsuccessful command, for recovery that races its reply. */
        val requestedRevision: ConversationWindowRevisionFfi? = null,
    ) : TimelinePageOutcome
}

/**
 * The authoritative window after this outcome: the newly installed page, or the one the handle still
 * holds. Empty only when a command was refused before any replacement had been installed.
 */
internal fun TimelinePageOutcome.pageOrCurrent(): TimelinePageFfi =
    when (this) {
        is TimelinePageOutcome.Advanced -> page
        is TimelinePageOutcome.Unchanged -> current ?: TimelinePageFfi(emptyList(), false, false)
    }

/** Where the reminder to save the private key stands for one account created by Sign up on this device. */
internal enum class PrivateKeyReminderStage {
    /** Sign up created the key here and it has not been copied or exported yet. */
    Pending,

    /** The private key was copied or exported, plain or encrypted. */
    Saved,

    /** The user chose Not now. */
    Dismissed,
}

/**
 * Remembers, per account, whether the chat list still reminds the user to save the private key (#4279). Only Sign
 * up on this device records an account, so imported, Amber and remote-signer accounts, and accounts created before
 * this existed, are never reminded. Copying or exporting the key, or Not now, retires the reminder for that account
 * alone. These are host presentation flags; they never touch the key.
 */
@Stable
internal class PrivateKeyReminders(
    private val preferences: SharedPreferences,
) {
    // Bumped on every write so composables that read a stage are redrawn.
    private var revision by mutableIntStateOf(0)

    /** The stage recorded for [accountIdHex], or null when the account was not created by Sign up here. */
    fun stage(accountIdHex: String?): PrivateKeyReminderStage? {
        revision
        val stored = accountIdHex?.let { preferences.getString(key(it), null) }
        return PrivateKeyReminderStage.entries.firstOrNull { it.name == stored }
    }

    /**
     * Whether the chat list shows the reminder for [account]: created by Sign up here and not yet retired, holding
     * its own key, signed in, and with at least one conversation ([hasConversations]).
     */
    fun shows(
        account: AccountSummaryFfi?,
        hasConversations: Boolean,
    ): Boolean {
        val ownsKey = account != null && account.localSigning && !account.externalSigning && !account.signedOut
        return ownsKey && hasConversations && stage(account.accountIdHex) == PrivateKeyReminderStage.Pending
    }

    /** Sign up created [accountIdHex] on this device, so its key exists nowhere else yet. */
    fun recordSignUp(accountIdHex: String) = write(accountIdHex, PrivateKeyReminderStage.Pending)

    /** The private key of [accountIdHex] was copied or exported. */
    fun markKeySaved(accountIdHex: String) = retire(accountIdHex, PrivateKeyReminderStage.Saved)

    /** Not now for [accountIdHex]. */
    fun dismiss(accountIdHex: String) = retire(accountIdHex, PrivateKeyReminderStage.Dismissed)

    /** Forgets [accountIdHex] after it signs out or is wiped, so a later sign-in with the key is never reminded. */
    fun forget(accountIdHex: String) = write(accountIdHex, null)

    private fun retire(
        accountIdHex: String,
        stage: PrivateKeyReminderStage,
    ) {
        if (stage(accountIdHex) == PrivateKeyReminderStage.Pending) write(accountIdHex, stage)
    }

    private fun write(
        accountIdHex: String,
        stage: PrivateKeyReminderStage?,
    ) {
        val editor = preferences.edit()
        if (stage == null) editor.remove(key(accountIdHex)) else editor.putString(key(accountIdHex), stage.name)
        editor.apply()
        revision++
    }

    private fun key(accountIdHex: String) = KEY_PREFIX + accountIdHex.trim().lowercase(Locale.ROOT)

    private companion object {
        const val KEY_PREFIX = "private_key_reminder."
    }
}
