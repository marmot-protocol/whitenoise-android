package dev.ipf.whitenoise.android.media

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Per-account body lifetimes shared by every host cache and its deferred producers. */
internal object AttachmentBodyFence {
    private val accounts = ConcurrentHashMap<String, Account>()

    /** A capture belongs to one account and cannot become current again after its generation advances. */
    internal class Token internal constructor(
        internal val account: Account,
        internal val generation: Long,
    )

    /** State remains monotonic for this process, including across sign-out and a later sign-in. */
    internal class Account {
        val generation = AtomicLong()
        val reconciling = AtomicBoolean()
    }

    /** Captures without waiting for cleanup; callers retry naturally after reconciliation completes. */
    fun capture(account: String): Token? {
        val state = accounts.getOrPut(account) { Account() }
        val token = Token(state, state.generation.get())
        return token.takeIf(::isCurrent)
    }

    /** Checks whether neither removal nor an active reconciliation has retired the capture. */
    fun isCurrent(token: Token): Boolean {
        val state = token.account
        return !state.reconciling.get() && state.generation.get() == token.generation
    }

    /** Retires existing producers atomically with respect to their final publication. */
    fun advance(account: String) {
        val state = accounts.getOrPut(account) { Account() }
        synchronized(state) { state.generation.incrementAndGet() }
    }

    /** Claims one nonblocking reconciliation owner and retires earlier captures before enumeration. */
    fun beginReconciliation(account: String): Boolean {
        val state = accounts.getOrPut(account) { Account() }
        return synchronized(state) {
            if (!state.reconciling.compareAndSet(false, true)) return@synchronized false
            state.generation.incrementAndGet()
            true
        }
    }

    /** Releases admission in the reconciliation owner's finally block, including after failed deletion. */
    fun endReconciliation(account: String) {
        accounts[account]?.let { state -> synchronized(state) { state.reconciling.set(false) } }
    }

    /** Checks and publishes under the same monitor used to retire the account's generation. */
    fun publish(
        token: Token,
        block: () -> Unit,
    ): Boolean =
        synchronized(token.account) {
            if (!isCurrent(token)) return@synchronized false
            block()
            true
        }
}

/** Number of pipe-delimited trailing segments (`group|message|index`) appended to a media cache key. */
private const val CACHE_KEY_SUFFIX_PARTS = 3

/** Removes only the group, display message and slot suffixes, preserving account labels containing delimiters. */
internal fun attachmentCacheAccount(key: String): String {
    var account = key
    repeat(CACHE_KEY_SUFFIX_PARTS) { account = account.substringBeforeLast('|', missingDelimiterValue = "") }
    return account.ifEmpty { key }
}
