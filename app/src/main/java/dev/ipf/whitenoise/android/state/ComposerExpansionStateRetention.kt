package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AccountAttentionStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

internal enum class RetainedComposerExpansionMode {
    Manual,
    FullScreen,
}

/** The minimum UI-only geometry needed to restore a user's explicit composer choice. */
internal data class RetainedComposerExpansion(
    val mode: RetainedComposerExpansionMode,
    val manualHeightDp: Float?,
)

/** Bundle-safe representation used by the main shell's existing saved-state boundary. */
internal data class SavedComposerExpansion(
    val accountRef: String,
    val groupIdHex: String,
    val mode: RetainedComposerExpansionMode,
    val manualHeightDp: Float?,
)

/**
 * Bounded Android UI state for manual composer geometry.
 *
 * Message text remains MDK-owned. Records are keyed only by account and
 * conversation; draft and UI revisions fence delayed send callbacks without
 * making ordinary edits change the stable lookup key.
 */
@Suppress("TooManyFunctions") // One bounded state machine owns every geometry lifecycle transition.
internal class ComposerExpansionStateRetention(
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
) {
    private data class Key(
        val accountRef: String,
        val groupIdHex: String,
    )

    private data class PendingSend(
        val uiRevision: Long,
        val recovery: RetainedComposerExpansion,
    )

    private data class Entry(
        val presentation: RetainedComposerExpansion?,
        val draftGeneration: Long,
        val uiRevision: Long,
        val pendingSend: PendingSend? = null,
    )

    private val entries = mutableStateMapOf<Key, Entry>()
    private val insertionOrder = ArrayDeque<Key>()
    private val listeners = linkedSetOf<(List<SavedComposerExpansion>) -> Unit>()
    private var nextUiRevision = 0L

    init {
        require(maxRecords > 0) { "maxRecords must be positive" }
    }

    /** Returns the current presentation for one exact account/conversation owner. */
    fun preferenceFor(
        accountRef: String,
        groupIdHex: String,
    ): RetainedComposerExpansion? = entries[Key(accountRef, groupIdHex)]?.presentation

    /** Returns the UI revision captured by a send, or null when the draft is automatic. */
    fun revisionFor(
        accountRef: String,
        groupIdHex: String,
    ): Long? = entries[Key(accountRef, groupIdHex)]?.uiRevision

    /** Records an explicit resize/toggle, or removes the override for Automatic. */
    @Suppress("ReturnCount") // Owner, staleness, and malformed-state guards must fail before mutation.
    fun update(
        accountRef: String,
        groupIdHex: String,
        preference: RetainedComposerExpansion?,
        draftGeneration: Long,
    ) {
        val key = Key(accountRef, groupIdHex)
        if (entries[key]?.draftGeneration?.let { draftGeneration < it } == true) return
        if (preference == null) {
            if (entries.remove(key) != null) {
                insertionOrder.remove(key)
                notifyListeners()
            }
            return
        }
        if (!preference.isValid() || accountRef.isBlank() || groupIdHex.isBlank()) return
        nextUiRevision += 1L
        entries[key] =
            Entry(
                presentation = preference,
                draftGeneration = draftGeneration,
                uiRevision = nextUiRevision,
            )
        insertionOrder.remove(key)
        insertionOrder.addLast(key)
        pruneToBound()
        notifyListeners()
    }

    /** Keeps a selected height while moving its stale-callback fence to the newest draft edit. */
    fun onDraftGenerationAdvanced(
        accountRef: String,
        groupIdHex: String,
        draftGeneration: Long,
    ) {
        val key = Key(accountRef, groupIdHex)
        val entry = entries[key] ?: return
        if (draftGeneration <= entry.draftGeneration) return
        if (entry.pendingSend != null) {
            entries.remove(key)
            insertionOrder.remove(key)
            notifyListeners()
        } else {
            entries[key] = entry.copy(draftGeneration = draftGeneration)
        }
    }

    /** Temporarily presents Automatic while retaining an exact failure recovery snapshot. */
    @Suppress("ReturnCount") // Each failed ownership fence returns without partially hiding state.
    fun onSendAccepted(
        accountRef: String,
        groupIdHex: String,
        draftGeneration: Long,
        uiRevision: Long?,
    ): Boolean {
        val key = Key(accountRef, groupIdHex)
        val entry = entries[key] ?: return uiRevision == null
        if (!entry.matches(draftGeneration, uiRevision) || entry.presentation == null) return false
        entries[key] =
            entry.copy(
                presentation = null,
                pendingSend = PendingSend(entry.uiRevision, entry.presentation),
            )
        notifyListeners()
        return true
    }

    /** Deletes the override only for the exact send that reached durable acceptance. */
    @Suppress("ReturnCount") // Missing and stale owners are distinct no-mutation guards.
    fun onSendDurablyAccepted(
        accountRef: String,
        groupIdHex: String,
        draftGeneration: Long,
        uiRevision: Long?,
    ): Boolean {
        val key = Key(accountRef, groupIdHex)
        val entry = entries[key] ?: return uiRevision == null
        if (!entry.matches(draftGeneration, uiRevision)) return false
        entries.remove(key)
        insertionOrder.remove(key)
        notifyListeners()
        return true
    }

    /** Restores a hidden override after a definite failure, if no newer draft or resize won. */
    @Suppress("ReturnCount") // Every generation/revision guard must precede the single restoring write.
    fun onSendTerminalFailure(
        accountRef: String,
        groupIdHex: String,
        draftGeneration: Long,
        uiRevision: Long?,
    ): Boolean {
        val key = Key(accountRef, groupIdHex)
        val entry = entries[key] ?: return false
        val pending = entry.pendingSend ?: return false
        if (!entry.matches(draftGeneration, uiRevision) || pending.uiRevision != uiRevision) return false
        entries[key] = entry.copy(presentation = pending.recovery, pendingSend = null)
        notifyListeners()
        return true
    }

    /** Deletes retained geometry when the owning group leaves the local lifecycle. */
    fun removeGroup(
        accountRef: String,
        groupIdHex: String,
    ) {
        val key = Key(accountRef, groupIdHex)
        if (entries.remove(key) != null) {
            insertionOrder.remove(key)
            notifyListeners()
        }
    }

    /** Deletes every retained record made inaccessible by account removal or sign-out. */
    fun removeAccount(accountRef: String) {
        val removed = entries.keys.filter { it.accountRef == accountRef }
        if (removed.isEmpty()) return
        removed.forEach(entries::remove)
        insertionOrder.removeAll(removed.toSet())
        notifyListeners()
    }

    /** Returns the recoverable choice; transient optimistic Automatic is never persisted. */
    fun savedRecords(): List<SavedComposerExpansion> =
        insertionOrder.mapNotNull { key ->
            val entry = entries[key] ?: return@mapNotNull null
            val preference = entry.pendingSend?.recovery ?: entry.presentation ?: return@mapNotNull null
            SavedComposerExpansion(
                accountRef = key.accountRef,
                groupIdHex = key.groupIdHex,
                mode = preference.mode,
                manualHeightDp = preference.manualHeightDp,
            )
        }

    /** Restores validated records only when no newer process-owned state exists. */
    fun restoreIfEmpty(records: List<SavedComposerExpansion>) {
        if (entries.isNotEmpty()) return
        records
            .mapNotNull { saved ->
                val preference = RetainedComposerExpansion(saved.mode, saved.manualHeightDp)
                saved
                    .takeIf {
                        saved.accountRef.isNotBlank() &&
                            saved.groupIdHex.isNotBlank() &&
                            preference.isValid()
                    }?.let { it to preference }
            }.takeLast(maxRecords)
            .forEach { (saved, preference) ->
                nextUiRevision += 1L
                val key = Key(saved.accountRef, saved.groupIdHex)
                entries[key] = Entry(preference, draftGeneration = 0L, uiRevision = nextUiRevision)
                insertionOrder.remove(key)
                insertionOrder.addLast(key)
            }
    }

    /** Immediately publishes every subsequent bounded snapshot until closed. */
    fun observe(listener: (List<SavedComposerExpansion>) -> Unit): AutoCloseable {
        listeners += listener
        listener(savedRecords())
        return AutoCloseable { listeners -= listener }
    }

    /** Accepts a callback only for the exact draft generation and UI revision it captured. */
    private fun Entry.matches(
        draftGeneration: Long,
        uiRevision: Long?,
    ): Boolean = this.draftGeneration == draftGeneration && this.uiRevision == uiRevision

    /** Rejects malformed restored geometry before it becomes observable Compose state. */
    private fun RetainedComposerExpansion.isValid(): Boolean =
        when (mode) {
            RetainedComposerExpansionMode.FullScreen -> manualHeightDp == null
            RetainedComposerExpansionMode.Manual -> manualHeightDp?.let { it.isFinite() && it > 0f } == true
        }

    /** Evicts least-recently-updated owners until the process UI bound is restored. */
    private fun pruneToBound() {
        while (entries.size > maxRecords) {
            entries.remove(insertionOrder.removeFirst())
        }
    }

    /** Publishes one immutable, bounded snapshot outside collection mutation. */
    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val snapshot = savedRecords()
        listeners.toList().forEach { it(snapshot) }
    }

    private companion object {
        const val DEFAULT_MAX_RECORDS = 32
    }
}

/** Saves the explicit sharing choice and returns false while the retryable error remains visible. */
suspend fun WhiteNoiseAppState.setTelemetryEnabled(enabled: Boolean): Boolean = diagnostics.choose(marmot(), enabled)

/** Retries the failed user choice, rather than discarding it with a passive settings read. */
internal suspend fun WhiteNoiseAppState.retryUsageDiagnostics() = diagnostics.retry(marmot())

/** Whether the current MDK policy has a confirmed explicit grant. */
fun WhiteNoiseAppState.isUsageDiagnosticsGranted(): Boolean = diagnostics.granted

/** MDK's always-on key-reveal security record shares the audit directory and is never part of a decline. */
internal const val KEY_REVEAL_AUDIT_FILE = "audit-key-reveal.jsonl"

/** The deferred diagnostics question of this install. */
internal val WhiteNoiseAppState.diagnosticsInvitation: DiagnosticsInvitation
    get() = auditUploadConsent.invitation

/**
 * Deletes the diagnostic logs kept before an answer. The recorder is already off, so no new file appears; the
 * key-reveal record is kept. Any failed deletion throws, leaving the deletion pending for the next start.
 */
internal suspend fun MarmotInterface.deleteUnsharedAuditLogs() {
    var failure: Throwable? = null
    auditLogFiles()
        .filter { it.fileName != KEY_REVEAL_AUDIT_FILE }
        .forEach { file ->
            runCatchingCancellable { deleteAuditLogFile(file.path) }.exceptionOrNull()?.let { failure = failure ?: it }
        }
    failure?.let { throw it }
}

/** Finishes audit setup after native startup: deletes logs left by an earlier decline or expiry. */
internal suspend fun WhiteNoiseAppState.afterAuditRuntimeStart(runtime: MarmotInterface) {
    auditLogSettingsMutex.withLock { auditUploadConsent.purgeUnsharedLogs { runtime.deleteUnsharedAuditLogs() } }
    watchDiagnosticsRecordingExpiry()
}

/**
 * Ends unanswered recording when its window passes while this process runs. The window is wall-clock time, so the
 * watch rechecks at least every minute instead of sleeping until the deadline, which would stretch in deep sleep.
 * Idempotent; called whenever recording may have started.
 */
internal fun WhiteNoiseAppState.watchDiagnosticsRecordingExpiry() {
    val invitation = diagnosticsInvitation
    if (!invitation.recording || invitation.expiryWatch?.isActive == true) return
    invitation.expiryWatch =
        notificationScope.launch {
            while (invitation.recording) {
                if (invitation.recordingDue()) expireUnansweredDiagnosticsRecording()
                val remaining = invitation.recordingRemainingMs() ?: break
                // A failed expiry leaves the window overdue; retry after a full interval.
                val interval = DIAGNOSTICS_INVITATION_EXPIRY_CHECK_MS
                delay(remaining.takeIf { it > 0L }?.coerceAtMost(interval) ?: interval)
            }
        }
}

/** Stops unanswered recording at the end of its window and deletes what it kept. */
internal suspend fun WhiteNoiseAppState.expireUnansweredDiagnosticsRecording() {
    runCatchingCancellable {
        marmotIo {
            val runtime = this
            auditLogSettingsMutex.withLock {
                // Settings already presents unshared recording as off, so only the files change.
                if (auditUploadConsent.expireUnansweredRecording(runtime)) {
                    auditUploadConsent.purgeUnsharedLogs { runtime.deleteUnsharedAuditLogs() }
                }
            }
        }
    }.onFailure { appStateDebug { "diagnostics invitation expiry failed: ${it.readableMessage()}" } }
}

/**
 * Not now on the chat-list card: declines both choices that are still open, which stops recording and deletes
 * the logs kept so far. Usage analytics was never collected, so only its decline is saved.
 */
internal suspend fun WhiteNoiseAppState.declineDiagnosticsInvitation(): Boolean {
    val logsDeclined = !diagnosticsInvitation.pending || setAuditLogsEnabled(false)
    val usageDeclined = !logsDeclined || !diagnostics.requiresChoice || setTelemetryEnabled(false)
    return logsDeclined && usageDeclined
}

/** The viewer's private display handle for [accountIdHex], or null when only the public identity applies. */
internal fun WhiteNoiseAppState.privateContactAvatarSource(
    accountIdHex: String,
    accountRef: String? = activeAccountRef,
): String? = contactAvatarSource(accountIdHex, accountRef)?.takeIf(PrivateContactAvatarLoader::isPrivate)

/**
 * The confirmed unread value MDK's live attention summary holds for [accountIdHex], or null while that account has no
 * Ready total. A Ready total already counts every chat and manual reminder, so it is exactly what the legacy
 * chat-list and roster fold would approximate and callers can skip that scan.
 */
internal fun WhiteNoiseAppState.readyMirrorUnreadValue(accountIdHex: String): AccountUnreadValue? {
    val account =
        runtimeMirrors.attention.latest
            ?.accounts
            ?.firstOrNull { it.accountIdHex == accountIdHex }
    val ready = account?.state as? AccountAttentionStateFfi.Ready ?: return null
    return AccountUnreadValue(ready.total.badgeCount(), AccountUnreadFreshness.CONFIRMED, false)
}
