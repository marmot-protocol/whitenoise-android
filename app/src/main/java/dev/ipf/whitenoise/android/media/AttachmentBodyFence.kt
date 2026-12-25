package dev.ipf.whitenoise.android.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Per-account body lifetimes shared by every host cache and its deferred producers. */
internal object AttachmentBodyFence {
    private val accounts = ConcurrentHashMap<String, Account>()
    private val reconciliationChangesState = MutableStateFlow(0L)

    /** Increments whenever an account reconciliation finishes so suspended thumbnail loaders resume cleanly. */
    val reconciliationChanges: StateFlow<Long> = reconciliationChangesState.asStateFlow()

    /** A capture belongs to one account and cannot become current again after its generation advances. */
    internal class Token internal constructor(
        internal val account: Account,
        internal val generation: Long,
    ) {
        /** Exact owning account label bound when this token was captured. */
        internal val accountRef: String
            get() = account.accountRef
    }

    /**
     * State remains monotonic for this process, including across sign-out and a later sign-in.
     *
     * Lock order: [ioLock] before [memoryLock]. Main-thread publishers acquire only [memoryLock] and never wait on
     * disk I/O or fsync held under [ioLock].
     */
    internal class Account(
        internal val accountRef: String,
    ) {
        val ioLock = Any()
        val memoryLock = Any()
        val generation = AtomicLong()
        val reconciling = AtomicBoolean()
    }

    /** Captures without waiting for cleanup; callers retry naturally after reconciliation completes. */
    fun capture(account: String): Token? {
        val state = accounts.getOrPut(account) { Account(account) }
        val token = Token(state, state.generation.get())
        return token.takeIf(::isCurrent)
    }

    /** Checks whether neither removal nor an active reconciliation has retired the capture. */
    fun isCurrent(token: Token): Boolean {
        val state = token.account
        return !state.reconciling.get() && state.generation.get() == token.generation
    }

    /** Checks both exact account ownership and generation currency, failing closed when null. */
    fun isCurrentFor(
        token: Token?,
        account: String,
    ): Boolean = token != null && token.accountRef == account && isCurrent(token)

    /** Orders loads and removals for [AttachmentRemovals]; a cleanup that is still running counts as later. */
    fun removalPosition(account: String): Long {
        val state = accounts.getOrPut(account) { Account(account) }
        return synchronized(state.memoryLock) {
            if (state.reconciling.get()) state.generation.get() - 1L else state.generation.get()
        }
    }

    /** Retires existing IO and memory producers atomically with respect to their final publication. */
    fun advance(account: String) {
        val state = accounts.getOrPut(account) { Account(account) }
        synchronized(state.ioLock) {
            synchronized(state.memoryLock) {
                state.generation.incrementAndGet()
            }
        }
    }

    /** Claims one nonblocking reconciliation owner and retires earlier captures before enumeration. */
    fun beginReconciliation(account: String): Boolean {
        val state = accounts.getOrPut(account) { Account(account) }
        return synchronized(state.ioLock) {
            synchronized(state.memoryLock) {
                if (!state.reconciling.compareAndSet(false, true)) return@synchronized false
                state.generation.incrementAndGet()
                true
            }
        }
    }

    /** Releases admission in the reconciliation owner's finally block, including after failed deletion. */
    fun endReconciliation(account: String) {
        val state = accounts[account] ?: return
        synchronized(state.ioLock) {
            synchronized(state.memoryLock) {
                state.reconciling.set(false)
            }
        }
        reconciliationChangesState.update { it + 1L }
    }

    /** Checks and publishes IO/disk work under [Account.ioLock], never contending with Main memory writes. */
    fun publish(
        token: Token,
        block: () -> Unit,
    ): Boolean =
        synchronized(token.account.ioLock) {
            if (!isCurrent(token)) return@synchronized false
            block()
            true
        }

    /** Publishes IO/disk work only when [token] is non-null, belongs to [account], and remains current. */
    fun publishFor(
        token: Token?,
        account: String,
        block: () -> Unit,
    ): Boolean = token != null && token.accountRef == account && publish(token, block)

    /** Checks and publishes fast in-memory/UI state under [Account.memoryLock], never blocked by disk I/O. */
    fun publishMemory(
        token: Token,
        block: () -> Unit,
    ): Boolean =
        synchronized(token.account.memoryLock) {
            if (!isCurrent(token)) return@synchronized false
            block()
            true
        }

    /** Publishes fast in-memory/UI state only when [token] is non-null, belongs to [account], and remains current. */
    fun publishMemoryFor(
        token: Token?,
        account: String,
        block: () -> Unit,
    ): Boolean = token != null && token.accountRef == account && publishMemory(token, block)
}

/** Number of pipe-delimited trailing segments (`group|message|index`) appended to a media cache key. */
private const val CACHE_KEY_SUFFIX_PARTS = 3

/** Removes only the group, display message and slot suffixes, preserving account labels containing delimiters. */
internal fun attachmentCacheAccount(key: String): String {
    var account = key
    repeat(CACHE_KEY_SUFFIX_PARTS) { account = account.substringBeforeLast('|', missingDelimiterValue = "") }
    return account.ifEmpty { key }
}
