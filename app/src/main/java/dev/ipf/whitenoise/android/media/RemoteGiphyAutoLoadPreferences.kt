package dev.ipf.whitenoise.android.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Device-local per-account consent for automatic remote GIPHY loads; defaults to off so opening a
 * chat never shares the viewer's IP address or requested GIF with GIPHY without explicit opt-in.
 */
internal class RemoteGiphyAutoLoadPreferences(
    context: Context,
    private val accountPresent: (String) -> Boolean,
) {
    private val preferences by lazy {
        context.getSharedPreferences("whitenoise.remote_giphy_auto_load", Context.MODE_PRIVATE)
    }

    private val choices by lazy {
        MutableStateFlow(preferences.all.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }.toMap())
    }
    val state by lazy { choices.asStateFlow() }
    private val consentRevisions = mutableMapOf<String, Long>()

    fun enabled(accountId: String): Boolean = choices.value[accountId] == true

    /** Fences a removed profile's in-flight write and deletes its choice without touching other profiles. */
    fun removeAccount(accountId: String) {
        synchronized(this) {
            consentRevisions[accountId] = (consentRevisions[accountId] ?: 0L) + 1
            choices.value = choices.value - accountId
            preferences.edit().remove(accountId).apply()
        }
    }

    /** Account removal revokes consent immediately and prunes stale device-local preferences. */
    fun retainAccounts(accountIds: Collection<String>): Set<String> =
        synchronized(this) {
            val keep = accountIds.toSet()
            val removed = choices.value.keys - keep
            (choices.value.keys + consentRevisions.keys - keep).forEach { id ->
                consentRevisions[id] = (consentRevisions[id] ?: 0L) + 1
            }
            choices.value = choices.value.filterKeys { it in keep }
            preferences.edit().also { editor -> removed.forEach(editor::remove) }.apply()
            removed
        }

    /** Revokes immediately and persists asynchronously independently of the settings screen lifetime. */
    fun revoke(accountId: String) {
        synchronized(this) {
            if (!accountPresent(accountId)) return
            consentRevisions[accountId] = (consentRevisions[accountId] ?: 0L) + 1
            choices.value = choices.value + (accountId to false)
            preferences.edit().putBoolean(accountId, false).apply()
        }
    }

    suspend fun setEnabled(
        accountId: String,
        enabled: Boolean,
    ): Boolean {
        val revision =
            synchronized(this) {
                ((consentRevisions[accountId] ?: 0L) + 1).also { consentRevisions[accountId] = it }
            }
        return withContext(Dispatchers.IO) {
            synchronized(this@RemoteGiphyAutoLoadPreferences) {
                if (!accountPresent(accountId) || consentRevisions[accountId] != revision) {
                    return@synchronized false
                }
                val previous = this@RemoteGiphyAutoLoadPreferences.enabled(accountId)
                if (!enabled) choices.value = choices.value + (accountId to false)
                val saved = preferences.edit().putBoolean(accountId, enabled).commit()
                if (saved) {
                    choices.value = choices.value + (accountId to enabled)
                } else {
                    preferences.edit().putBoolean(accountId, previous).apply()
                    choices.value = choices.value + (accountId to previous)
                }
                saved
            }
        }
    }

    companion object {
        internal const val PREFERENCES_NAME = "whitenoise.remote_giphy_auto_load"
    }
}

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

    fun isApproved(
        accountRef: String?,
        groupIdHex: String,
        url: String,
    ): Boolean {
        val owner = accountRef ?: return false
        return synchronized(lock) { Key(owner, groupIdHex, url) in approvedUrls }
    }

    fun clearAccount(accountRef: String) {
        synchronized(lock) {
            if (approvedUrls.removeAll { it.accountRef == accountRef }) revisions.value += 1L
        }
    }

    fun clear() {
        synchronized(lock) {
            if (approvedUrls.isNotEmpty()) {
                approvedUrls.clear()
                revisions.value += 1L
            }
        }
    }
}
