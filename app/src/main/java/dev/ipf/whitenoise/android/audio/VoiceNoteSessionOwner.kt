package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** One chat's first-bind recovery while its disk work runs; a removal or purge makes its result stale. */
private class PendingRecovery {
    var stale = false

    /** The recovery's coroutine; an account purge joins it so its renames and deletes finish first. */
    lateinit var job: Job
}

/** One finalized recording while its Keystore encryption and atomic commit run off Main. */
private class PendingCommit {
    @Volatile
    var stopReason: VoiceRecordingStopReason? = null
    var stale = false
    lateinit var job: Job
}

/** Callbacks a chat's recorder reports to its process-level owner. */
internal class VoiceRecorderHooks(
    val outputDirectory: File,
    val onPermissionRequest: () -> Boolean,
    val onRecordingStarted: () -> Unit,
    val onRecordingComplete: (File, Long) -> Unit,
    val onReleasedRecordingComplete: (File, Long) -> Unit,
    val onError: (Throwable) -> Unit,
    val onAutomaticStop: (VoiceRecordingStopReason) -> Unit,
)

/** What a chat's voice note is doing, for surfaces outside the chat. */
internal enum class VoiceNoteActivity { None, Recording, Paused, Draft }

/**
 * Process-level owner of voice-note capture and unsent drafts, keyed by account and chat. A locked take keeps its
 * recorder when its chat closes; a finished take waits as that chat's draft until it is sent or discarded. Screens
 * bind to present a chat's recorder and draft and never own either. Its state is confined to [scope]'s main thread;
 * the index of drafts left by an earlier process, and each chat's recovery, run on [io] and publish into that state.
 */
@Stable
@Suppress("TooManyFunctions") // Chat, account and foreground events share this recorder owner.
internal class VoiceNoteSessionOwner(
    private val store: VoiceDraftStore,
    private val newController: (VoiceNoteKey, VoiceRecorderHooks) -> VoiceRecordingController,
    private val presentError: (Throwable) -> Unit,
    private val presentElsewhere: () -> Unit,
    private val hasMicrophonePermission: () -> Boolean = { false },
    private val startForeground: (String) -> Boolean = { false },
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val controllers = mutableStateMapOf<VoiceNoteKey, VoiceRecordingController>()
    private val drafts = mutableStateMapOf<VoiceNoteKey, VoiceDraft>()
    private val lost = mutableStateListOf<VoiceNoteKey>()
    private val recovered = mutableSetOf<VoiceNoteKey>()
    private val permissionRequests = mutableMapOf<VoiceNoteKey, () -> Boolean>()
    private val bindingVersions = mutableStateMapOf<VoiceNoteKey, Int>()

    /** Chats whose recovery is still on disk: they cannot record yet, and eviction reads their draft as unknown. */
    private val recoveries = mutableStateMapOf<VoiceNoteKey, PendingRecovery>()

    /** Chats whose finished recording is encrypting on [io]; blocks overlapping capture and waits before purge. */
    private val pendingCommits = mutableStateMapOf<VoiceNoteKey, PendingCommit>()

    /** The draft each chat's recovery published: it existed before this process, so it is not a new capture. */
    private val restoredFiles = mutableMapOf<VoiceNoteKey, File>()

    /** Accounts whose purge has begun: no recovery or recording starts in their chats until it ends. */
    private val purgingAccounts = mutableListOf<String>()

    /** Removed chats whose directory a worker is deleting, once per running removal; the same rule applies. */
    private val purgingChats = mutableListOf<VoiceNoteKey>()

    /** Chat directories holding an earlier process's draft; null until the current index load publishes. */
    private var persisted by mutableStateOf<Set<String>?>(null)
    private var indexLoad: Job? = null
    private var foregroundRequest: Pair<VoiceNoteKey, String>? = null
    private val sendOnArrival = mutableMapOf<VoiceNoteKey, File>()
    private val chatNames = mutableMapOf<VoiceNoteKey, String>()

    init {
        reloadDraftIndex()
    }

    /**
     * Presents [key]'s recorder to a visible chat: the live one if this chat is recording, otherwise a fresh idle one.
     * The first bind in a process restores the chat's draft from disk off the main thread; the draft, or a lost take,
     * publishes when that finishes.
     */
    fun bind(
        key: VoiceNoteKey,
        onPermissionRequest: () -> Boolean,
    ): VoiceRecordingController {
        permissionRequests[key] = onPermissionRequest
        if (recovered.add(key) && key !in controllers) recover(key)
        return controllers.getOrPut(key) { newController(key, hooks(key)) }
    }

    /** Changes when chat teardown revokes the recorder that an open conversation may still be presenting. */
    fun bindingVersion(key: VoiceNoteKey): Int = bindingVersions[key] ?: 0

    /**
     * The chat closed. A locked or paused take keeps recording, a hold in progress is kept as a draft, and an idle
     * recorder is released. A recorder still closing a take stays until it delivers the draft; it holds nothing after.
     */
    fun unbind(
        key: VoiceNoteKey,
        controller: VoiceRecordingController,
    ) {
        if (controllers[key] !== controller) return
        permissionRequests.remove(key)
        sendOnArrival.remove(key)
        when {
            controller.isRecording && !controller.locked -> controller.interrupt()
            controller.isRecording || controller.isFinalizing -> Unit
            else -> {
                controllers.remove(key)
                controller.release()
            }
        }
    }

    /** The chat's finished, unsent take, if one is waiting. */
    fun draft(key: VoiceNoteKey): VoiceDraft? = drafts[key]

    fun takeImmediateSend(
        key: VoiceNoteKey,
        file: File,
    ): Boolean = sendOnArrival.remove(key, file)

    /** True once per lost take, so the chat can explain that a recording ended with the app. */
    fun takeLost(key: VoiceNoteKey): Boolean = lost.remove(key)

    /** Whether a lost take waits to be explained; recovery can find one after the chat has composed. */
    fun hasLostTake(key: VoiceNoteKey): Boolean = key in lost

    /** Whether a recording in a different chat holds the microphone. */
    fun recordingElsewhere(key: VoiceNoteKey): Boolean =
        controllers.any { (other, controller) -> other != key && (controller.isRecording || controller.isFinalizing) }

    /** A locked or paused recording stays controllable as navigation moves away. */
    fun persistentRecorder(visible: VoiceNoteKey?): VoiceRecordingController? =
        controllers.entries
            .firstOrNull { (key, recorder) ->
                key != visible && recorder.isRecording && (recorder.locked || recorder.isPaused)
            }?.value

    /** For chat rows and notices: recording, paused, a waiting draft, or nothing. */
    fun activity(key: VoiceNoteKey): VoiceNoteActivity {
        val controller = controllers[key]
        return when {
            controller?.isRecording == true && controller.isPaused -> VoiceNoteActivity.Paused
            controller?.isRecording == true -> VoiceNoteActivity.Recording
            draft(key) != null || persistedDraft(key) == true -> VoiceNoteActivity.Draft
            else -> VoiceNoteActivity.None
        }
    }

    /**
     * Whether eviction readback could close capture or clear a saved take for the exact chat. Until the draft index
     * loads, and while the chat's own recovery runs, an earlier process's draft is unknown and still needs readback.
     * During a purge the purge owner handles that take.
     */
    fun hasCaptureOrDraft(key: VoiceNoteKey): Boolean {
        val recorder = controllers[key]
        return recorder?.isFinalizing == true ||
            key in pendingCommits ||
            activity(key) != VoiceNoteActivity.None ||
            persistedDraft(key) == null
    }

    /**
     * Captures the current recorder, start request and saved take so a delayed eviction cannot retire a newer one. A
     * recovery pending at capture may later publish the chat's existing draft; that is the same take, not a newer one.
     */
    fun captureTargetIsCurrent(key: VoiceNoteKey): () -> Boolean {
        val recorder = controllers[key]
        val generation = recorder?.captureGeneration
        val file = drafts[key]?.file
        val recovering = key in recoveries
        return {
            controllers[key] === recorder &&
                recorder?.captureGeneration == generation &&
                savedTakeIsCurrent(key, file, recovering)
        }
    }

    /** The saved take is still [file], or a recovery pending at capture has since published the chat's old draft. */
    private fun savedTakeIsCurrent(
        key: VoiceNoteKey,
        file: File?,
        recovering: Boolean,
    ): Boolean {
        val current = drafts[key]?.file
        return current == file || (recovering && file == null && current == restoredFiles[key])
    }

    /** Commits Discard for exactly the published draft [file] before clearing its presentation. */
    fun consume(
        key: VoiceNoteKey,
        file: File,
    ): Boolean {
        if (drafts[key]?.file != file || !store.delete(key, file)) return false
        drafts.remove(key)
        restoredFiles.remove(key)
        return true
    }

    /** The queue can take ownership only after the exact draft can no longer be recovered as unsent. */
    fun consumeForQueue(
        key: VoiceNoteKey,
        file: File,
    ): Boolean {
        if (drafts[key]?.file != file || !store.consumeAccepted(key, file)) return false
        drafts.remove(key)
        restoredFiles.remove(key)
        return true
    }

    /** The chat explained an automatic stop; clears the notice immediately and persists off Main. */
    fun acknowledgeStop(key: VoiceNoteKey) {
        val draft = drafts[key] ?: return
        drafts[key] = draft.copy(stopReason = null)
        scope.launch {
            val saved = withContext(io) { store.withStopReason(key, draft, null) }
            if (drafts[key]?.file == saved.file) drafts[key] = saved
        }
    }

    /** Stops the account's capture while keeping its saved takes recoverable. */
    fun stopAccountCapture(accountRef: String) {
        controllers.keys.filter { it.accountRef == accountRef }.forEach(::forget)
    }

    /**
     * Eagerly encrypts any legacy plaintext `take-*.m4a` drafts off Main through this owner's store,
     * respecting the main-thread eviction fence and active purges.
     */
    internal fun migrateLegacyDrafts() {
        scope.launch {
            if (purgingAccounts.isNotEmpty() || purgingChats.isNotEmpty()) return@launch
            val legacyChats = withContext(io) { store.legacyDraftDirectories() }
            if (legacyChats.isEmpty() || purgingAccounts.isNotEmpty() || purgingChats.isNotEmpty()) return@launch
            val allowed = store.withoutFenced(legacyChats)
            if (allowed.isNotEmpty()) {
                withContext(io) { store.migrateLegacyDrafts(allowed) }
            }
        }
    }

    /**
     * Deletes only this account's saved takes after it has been removed and reports whether they are gone. A recovery
     * can rename an index after a delete has listed its directory, so the delete first waits for the account's running
     * recoveries, and no new one starts until it ends. The in-memory takes are cleared before the first suspension and
     * the files are deleted on [io].
     */
    suspend fun purgeAccountDrafts(accountRef: String): Boolean {
        purgingAccounts += accountRef
        try {
            val recovering = recoveries.filterKeys { it.accountRef == accountRef }
            val committing = pendingCommits.filterKeys { it.accountRef == accountRef }
            recovering.keys.forEach(::supersedeRecovery)
            committing.values.forEach { it.stale = true }
            restoredFiles.keys.removeAll { it.accountRef == accountRef }
            forgetAccountSessions(accountRef)
            drafts.keys.removeAll { it.accountRef == accountRef }
            lost.removeAll { it.accountRef == accountRef }
            invalidateDraftIndex()
            recovering.values.forEach { it.job.join() }
            committing.values.forEach { it.job.join() }
            return withContext(io) { store.purgeAccount(accountRef) }
        } finally {
            purgingAccounts -= accountRef
            reloadDraftIndex()
        }
    }

    /**
     * Revokes capture and clears the chat's takes before the first suspension, then hands the delete of the chat's
     * files to [purge], which lets confirmed removal journal its work first and runs the delete on [io].
     */
    suspend fun onTargetRemoved(
        accountRef: String,
        groupIdHex: String,
        purge: suspend (deleteDraft: () -> Boolean) -> Boolean = { withContext(io) { it() } },
    ): Boolean {
        val key = VoiceNoteKey(accountRef, groupIdHex)
        if (key in permissionRequests) bindingVersions[key] = bindingVersion(key) + 1
        forget(key)
        supersedeRecovery(key)
        val committing = pendingCommits[key]?.also { it.stale = true }
        restoredFiles.remove(key)
        chatNames.remove(key)
        drafts.remove(key)
        lost.remove(key)
        recovered.add(key)
        invalidateDraftIndex()
        purgingChats += key
        try {
            committing?.job?.join()
            return purge { store.purge(key) }
        } finally {
            purgingChats.remove(key)
            reloadDraftIndex()
        }
    }

    /** Fence both recorder paths while moving a finished take. Recovery never runs over live capture. */
    @Suppress("ReturnCount")
    suspend fun moveDraft(
        old: VoiceNoteKey,
        head: VoiceNoteKey,
        stillCurrent: () -> Boolean,
    ) {
        val keys = listOf(old, head)
        for (key in keys) {
            pendingCommits[key]?.job?.join()
            recoveries[key]?.job?.join()
        }
        if (!stillCurrent() || keys.any { !availableForUpgrade(it) }) return
        purgingChats.addAll(keys)
        try {
            withContext(kotlinx.coroutines.NonCancellable) {
                if (withContext(io) { store.moveDraft(old, head) }) {
                    drafts.remove(old)
                    restoredFiles.remove(old)
                    sendOnArrival.remove(old)
                    invalidateDraftIndex()
                    recovered.remove(head)
                }
            }
        } finally {
            keys.forEach { purgingChats.remove(it) }
            val bound = head in controllers && head !in drafts
            if (bound && stillCurrent() && recovered.add(head)) recover(head)
            reloadDraftIndex()
        }
    }

    /** Check the eviction fence on its owner thread, including captures which started during a join. */
    private fun availableForUpgrade(key: VoiceNoteKey): Boolean {
        val controller = controllers[key]
        return !isPurging(key) &&
            store.canRecord(key) &&
            key !in recoveries &&
            key !in pendingCommits &&
            controller?.isRecording != true &&
            controller?.isFinalizing != true
    }

    fun foregroundRecorder(token: String): VoiceRecordingController? {
        val (key, requestedToken) = foregroundRequest ?: return null
        return controllers[key].takeIf { token == requestedToken }
    }

    private fun requestForeground(key: VoiceNoteKey) {
        val token = UUID.randomUUID().toString()
        foregroundRequest = key to token
        if (!startForeground(token)) foregroundRequest = null
    }

    /** Android silences a background microphone, so a take without foreground protection becomes a draft now. */
    fun onAppBackgrounded() {
        controllers.forEach { (key, recorder) ->
            if (recorder.isRecording && foregroundRequest?.first != key) recorder.interrupt()
        }
    }

    /** Finalizes every active or tail-closing take, including foreground capture, preserving drafts (#5130). */
    fun interruptActiveCapture() {
        controllers.values.forEach { recorder ->
            if (recorder.isRecording || recorder.isFinalizing) recorder.interrupt()
        }
    }

    /** Task dismissal from Recents closes the microphone immediately while preserving the encrypted draft (#5130). */
    fun onTaskRemoved() {
        interruptActiveCapture()
    }

    /**
     * A draft left by an earlier process for a chat whose recovery has not published; the chat restores it when it
     * binds. Null while the index loads, and while the chat's recovery runs unless the index lists it: callers never
     * read the store for it. An active purge owns the take and keeps it unavailable.
     */
    private fun persistedDraft(key: VoiceNoteKey): Boolean? {
        val names = persisted
        val recovering = key in recoveries
        return when {
            isPurging(key) -> false
            key in recovered && !recovering -> false
            names == null -> null
            chatNames.getOrPut(key) { store.chatName(key) } in names -> true
            recovering -> null
            else -> false
        }
    }

    private fun isPurging(key: VoiceNoteKey): Boolean = key.accountRef in purgingAccounts || key in purgingChats

    /** Drops the published index and any walk in flight, which may list directories a purge is about to delete. */
    private fun invalidateDraftIndex() {
        persisted = null
        indexLoad?.cancel()
    }

    /**
     * Forgets the index and walks the store again off the main thread. A purge cancels the walk it may have
     * overtaken, and a cancelled `withContext` never returns its result, so only a walk started after the latest
     * purge publishes. A restored eviction isolates its directory and lifts its fence without telling this owner, so
     * a walk that overlapped an isolation is run again. The eviction fence is main-thread state, so it filters the
     * walked chats back on the main thread, as it stands when the index publishes. While any purge runs the index
     * stays empty, and the last purge to end walks again.
     */
    private fun reloadDraftIndex() {
        invalidateDraftIndex()
        if (purgingAccounts.isNotEmpty() || purgingChats.isNotEmpty()) return
        indexLoad =
            scope.launch {
                var walked: Set<String>
                do {
                    val isolations = store.isolations
                    walked = withContext(io) { store.draftDirectories() }
                } while (store.isolations != isolations)
                persisted = store.withoutFenced(walked)
            }
    }

    /** Chats whose per-session bookkeeping this owner still holds, for the retention tests. */
    internal fun retainedEntries(): Int = recovered.size + chatNames.size + restoredFiles.size + bindingVersions.size

    /** A purged account has no chats left to present, so its per-chat session bookkeeping goes with its drafts. */
    private fun forgetAccountSessions(accountRef: String) {
        recovered.removeAll { it.accountRef == accountRef }
        chatNames.keys.removeAll { it.accountRef == accountRef }
        bindingVersions.keys.removeAll { it.accountRef == accountRef }
    }

    private fun forget(key: VoiceNoteKey) {
        permissionRequests.remove(key)
        sendOnArrival.remove(key)
        if (foregroundRequest?.first == key) foregroundRequest = null
        controllers.remove(key)?.release()
    }

    /**
     * Restores the chat's draft on [io], after checking the main-thread eviction fence. Recording waits until the disk
     * work ends, even after a removal or purge has made its result stale, because it deletes unfinished recorder files
     * in the chat's directory.
     */
    private fun recover(key: VoiceNoteKey) {
        if (!store.canRecord(key) || isPurging(key)) return
        val pending = PendingRecovery()
        recoveries[key] = pending
        pending.job =
            scope.launch {
                val recovery =
                    try {
                        withContext(io) { store.recover(key) }
                    } finally {
                        recoveries.remove(key)
                    }
                if (!pending.stale) publish(key, recovery)
            }
    }

    /** Presents what the chat's current recovery found: its restored draft, or a take lost with the process. */
    private fun publish(
        key: VoiceNoteKey,
        recovery: VoiceDraftRecovery,
    ) {
        when (recovery) {
            is VoiceDraftRecovery.Ready -> {
                restoredFiles[key] = recovery.draft.file
                drafts[key] = recovery.draft
            }
            VoiceDraftRecovery.Lost -> lost += key
            VoiceDraftRecovery.None -> Unit
        }
    }

    /**
     * The take recovery restored still waits, possibly before review has adopted it, so a new recording would discard
     * it unseen.
     */
    private fun restoredTakeWaits(key: VoiceNoteKey): Boolean {
        val waiting = drafts[key]?.file ?: return false
        return waiting == restoredFiles[key]
    }

    /** A removal or purge committed after the chat's recovery read the disk, so it must not publish. */
    private fun supersedeRecovery(key: VoiceNoteKey) {
        recoveries[key]?.stale = true
    }

    private fun hooks(key: VoiceNoteKey) =
        VoiceRecorderHooks(
            outputDirectory = store.directory(key),
            onPermissionRequest = { prepareRecording(key) },
            onRecordingStarted = { requestForeground(key) },
            onRecordingComplete = { file, durationMs -> complete(key, file, durationMs) },
            onReleasedRecordingComplete = { file, durationMs ->
                complete(key, file, durationMs, sendImmediately = true)
            },
            onError = { error -> if (recordingElsewhere(key)) presentElsewhere() else presentError(error) },
            onAutomaticStop = { reason ->
                pendingCommits[key]?.let { it.stopReason = reason }
                drafts[key]?.let { draft ->
                    drafts[key] = draft.copy(stopReason = reason)
                    scope.launch {
                        val updated = withContext(io) { store.withStopReason(key, draft, reason) }
                        if (drafts[key]?.file == updated.file) drafts[key] = updated
                    }
                }
            },
        )

    /**
     * Waits for the chat's recovery, which deletes unfinished recorder files, and for the user to send or discard the
     * take it restored, then honors the visible chat's send gate before requesting permission or opening a new file.
     * A chat or account whose drafts are being purged cannot start a take, since the purge is about to delete its
     * directory.
     */
    private fun prepareRecording(key: VoiceNoteKey): Boolean =
        !isPurging(key) &&
            key !in recoveries &&
            key !in pendingCommits &&
            !restoredTakeWaits(key) &&
            store.canRecord(key) &&
            (permissionRequests[key]?.invoke() ?: hasMicrophonePermission()) &&
            store.recordingDirectory(key).isDirectory

    private fun complete(
        key: VoiceNoteKey,
        file: File,
        durationMs: Long,
        sendImmediately: Boolean = false,
    ) {
        if (!store.canRecord(key) || isPurging(key)) {
            scope.launch(io) { file.delete() }
            presentError(VoiceRecordingSaveException())
            return
        }
        val pending = PendingCommit()
        pendingCommits[key] = pending
        pending.job =
            scope.launch {
                try {
                    val committed =
                        withContext(io) {
                            store.commit(key, file, durationMs, stopReason = pending.stopReason)
                        }
                    if (pending.stale) {
                        if (committed != null) withContext(io) { store.delete(key, committed.file) }
                        return@launch
                    }
                    if (committed == null) {
                        withContext(io) { file.delete() }
                        presentError(VoiceRecordingSaveException())
                        return@launch
                    }
                    val finalDraft =
                        pending.stopReason
                            ?.takeIf { committed.stopReason != it }
                            ?.let { reason -> withContext(io) { store.withStopReason(key, committed, reason) } }
                            ?: committed
                    if (pending.stale) {
                        withContext(io) { store.delete(key, finalDraft.file) }
                        return@launch
                    }
                    if (sendImmediately && key in permissionRequests) sendOnArrival[key] = finalDraft.file
                    drafts[key] = finalDraft
                } finally {
                    if (pendingCommits[key] === pending) pendingCommits.remove(key)
                }
            }
    }
}
