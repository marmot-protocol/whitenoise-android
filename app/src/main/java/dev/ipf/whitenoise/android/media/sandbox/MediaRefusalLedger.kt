package dev.ipf.whitenoise.android.media.sandbox

import java.util.Collections
import java.util.WeakHashMap

/**
 * The quarantined source keys of one image session, each until its expiry, holding at most [limit] keys with
 * the oldest dropped first. Every domain lane checks and records refusals at once, so each access holds the
 * ledger's own lock — no admission semaphore serializes them any longer.
 */
internal class MediaRefusalLedger(
    private val limit: Int = MediaDecodePolicy.MAX_REFUSALS,
) {
    private val lock = Any()
    private val expiries = LinkedHashMap<String, Long>()

    /** Whether [key] is still quarantined at [now]. */
    fun refused(
        key: String,
        now: Long,
    ): Boolean = synchronized(lock) { (expiries[key] ?: 0L) > now }

    /** Quarantines [key] until [until] as the newest entry, then drops the oldest keys beyond the bound. */
    fun refuse(
        key: String,
        until: Long,
    ) {
        synchronized(lock) {
            expiries.remove(key)
            expiries[key] = until
            val oldest = expiries.keys.iterator()
            while (expiries.size > limit) {
                oldest.next()
                oldest.remove()
            }
        }
    }

    /** How many keys are held, quarantined or expired. */
    fun size(): Int = synchronized(lock) { expiries.size }

    /** Drops every key for the content whose digest the key ends with [suffix]. */
    private fun forgiveSuffix(suffix: String) {
        synchronized(lock) { expiries.keys.removeAll { it.endsWith(suffix) } }
    }

    /** Whether any key for the content whose digest the key ends with [suffix] is still quarantined at [now]. */
    private fun refusedSuffix(
        suffix: String,
        now: Long,
    ): Boolean = synchronized(lock) { expiries.any { (key, until) -> until > now && key.endsWith(suffix) } }

    init {
        synchronized(live) { live += this }
    }

    companion object {
        // Every session's ledger, held weakly so a retired session's ledger is collected with it.
        private val live: MutableSet<MediaRefusalLedger> = Collections.newSetFromMap(WeakHashMap())

        /** Whether the content with plaintext digest [sha256Hex] is quarantined in any session at [now]. */
        fun refusedAnywhere(
            sha256Hex: String,
            now: Long,
        ): Boolean {
            val ledgers = synchronized(live) { live.toList() }
            return ledgers.any { it.refusedSuffix(":$sha256Hex", now) }
        }

        /**
         * Forgives the content with plaintext digest [sha256Hex] in every session, for a deliberate user Retry: its
         * next decode runs again instead of failing at once for the rest of the cooldown, and a failure quarantines it
         * anew. Automatic decodes of any other content keep their quarantine (#4902).
         */
        fun forgive(sha256Hex: String) {
            val suffix = ":" + sha256Hex.lowercase()
            val ledgers = synchronized(live) { live.toList() }
            ledgers.forEach { it.forgiveSuffix(suffix) }
        }
    }
}
