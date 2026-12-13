package dev.ipf.whitenoise.android.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory-only approval set for GIF URLs explicitly picked or tapped within a specific account
 * and conversation during this process lifetime. Scoped by `(accountRef, groupIdHex, url)` so an
 * approval in one chat never bypasses consent, invite, or block holds in another chat or account.
 */
internal object RemoteGiphyAutoLoadSession {
    private data class Key(
        val accountRef: String,
        val groupIdHex: String,
        val url: String,
    )

    private const val MAX_APPROVED_URLS = 256
    private val lock = Any()
    private val approvedUrls = LinkedHashSet<Key>()
    private val revisions = MutableStateFlow(0L)
    val revision = revisions.asStateFlow()

    /**
     * Records [url] as approved for this account and chat; a null account is ignored, and the oldest entries drop past
     * the cap.
     */
    fun approve(
        accountRef: String?,
        groupIdHex: String,
        url: String,
    ) {
        val owner = accountRef ?: return
        val key = Key(owner, groupIdHex, url)
        synchronized(lock) {
            approvedUrls.remove(key)
            approvedUrls.add(key)
            while (approvedUrls.size > MAX_APPROVED_URLS) {
                val oldest = approvedUrls.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
            revisions.value += 1L
        }
    }

    /** True only when [url] was approved for exactly this account and chat in this process. */
    fun isApproved(
        accountRef: String?,
        groupIdHex: String,
        url: String,
    ): Boolean {
        val owner = accountRef ?: return false
        return synchronized(lock) { Key(owner, groupIdHex, url) in approvedUrls }
    }

    /** Drops every approval that belongs to [accountRef], e.g. on account removal. */
    fun clearAccount(accountRef: String) {
        synchronized(lock) {
            if (approvedUrls.removeAll { it.accountRef == accountRef }) revisions.value += 1L
        }
    }

    /** Drops all approvals, e.g. on sign-out or an app-data wipe. */
    fun clear() {
        synchronized(lock) {
            if (approvedUrls.isNotEmpty()) {
                approvedUrls.clear()
                revisions.value += 1L
            }
        }
    }
}
