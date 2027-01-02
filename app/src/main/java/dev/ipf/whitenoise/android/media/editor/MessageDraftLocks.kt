package dev.ipf.whitenoise.android.media.editor

import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class DraftKey(
    val accountRef: String,
    val groupIdHex: String,
)

internal class MessageDraftLocks {
    private val tableGuard = Any()
    private val table = mutableMapOf<DraftKey, DraftLock>()

    /** Runs [block] holding [key]'s lock, dropping the lock entry once no caller waits on it. */
    suspend fun <T> withLock(
        key: DraftKey,
        block: suspend () -> T,
    ): T {
        val entry =
            synchronized(tableGuard) {
                table.getOrPut(key) { DraftLock() }.also { it.users += 1 }
            }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(tableGuard) {
                entry.users -= 1
                if (entry.users == 0 && table[key] === entry) table.remove(key)
            }
        }
    }

    private class DraftLock(
        val mutex: Mutex = Mutex(),
        var users: Int = 0,
    )
}

internal class MessageDraftMutationGenerations {
    private val lock = Any()
    private val lifetimes = mutableMapOf<DraftKey, StalenessGuard>()

    private val textFences = mutableMapOf<DraftKey, TextFence>()

    private data class TextFence(
        val write: Long,
        val recovery: Long = write,
    )

    /**
     * Accepts a new mutation for [key] and returns its guarded generation. With [fencesText] false, it still supersedes
     * earlier cleanup and hydration while preserving text writes for attachment changes.
     */
    fun advance(
        key: DraftKey,
        fencesText: Boolean = true,
    ): MessageDraftGeneration =
        synchronized(lock) {
            val generation = lifetime(key).advance()
            if (fencesText) textFences[key] = TextFence(generation)
            MessageDraftGeneration(generation)
        }

    /** Atomically accepts a mutation only while [expected] still owns [key]. */
    fun advanceIfCurrent(
        key: DraftKey,
        expected: MessageDraftGeneration,
    ): MessageDraftGeneration? =
        synchronized(lock) {
            val generation = lifetime(key).advanceIfCurrent(expected.value) ?: return@synchronized null
            textFences[key] = TextFence(generation)
            MessageDraftGeneration(generation)
        }

    /** Captures the mutation generation currently visible for [key]. */
    fun current(key: DraftKey) = synchronized(lock) { MessageDraftGeneration(lifetime(key).capture()) }

    /** Reports whether [generation] remains the newest accepted mutation for [key]. */
    fun isCurrent(
        key: DraftKey,
        generation: MessageDraftGeneration,
    ): Boolean = synchronized(lock) { lifetime(key).isCurrent(generation.value) }

    /**
     * Reports whether text accepted at [generation] may still be written: no mutation has landed since it except
     * attachment-only ones.
     */
    fun isTextCurrent(
        key: DraftKey,
        generation: MessageDraftGeneration,
    ): Boolean =
        synchronized(lock) {
            isTextCurrentLocked(key, generation)
        }

    /** Claims transcript recovery across attachment changes and successful sends, until the text changes. */
    fun advanceIfRecoveryCurrent(
        key: DraftKey,
        expected: MessageDraftGeneration,
    ): MessageDraftGeneration? =
        synchronized(lock) {
            val recovery = textFences[key]?.recovery ?: 0L
            if (expected.value in recovery..lifetime(key).capture()) advance(key) else null
        }

    /** Retires writes of sent text and keeps overlapping dictation recovery in the same text revision. */
    fun advanceForTextCleanup(
        key: DraftKey,
        expected: MessageDraftGeneration,
    ): MessageDraftGeneration? =
        synchronized(lock) {
            if (!isTextCurrentLocked(key, expected)) return@synchronized null
            advance(key, fencesText = false).also { generation ->
                textFences[key] = TextFence(generation.value, textFences[key]?.recovery ?: 0L)
            }
        }

    private fun isTextCurrentLocked(
        key: DraftKey,
        expected: MessageDraftGeneration,
    ): Boolean = expected.value in (textFences[key]?.write ?: 0L)..lifetime(key).capture()

    /** Returns the single staleness primitive assigned to one draft key. */
    private fun lifetime(key: DraftKey): StalenessGuard = lifetimes.getOrPut(key, ::StalenessGuard)
}

/** Runs [block] serialized with all local composer draft mutations for [accountRef] and [groupIdHex]. */
internal suspend fun <T> MessageDraftRepository.withDraftLock(
    accountRef: String,
    groupIdHex: String,
    block: suspend () -> T,
): T = draftLocks.withLock(DraftKey(accountRef, groupIdHex), block)
