package dev.ipf.whitenoise.android.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Shared preferences file holding the per-account public JPEG preview consent. */
internal const val PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME = "whitenoise.public_jpeg_previews"

/** Shared preferences file holding the per-account automatic remote GIPHY load consent. */
internal const val REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME = "whitenoise.remote_giphy_auto_load"

/**
 * Device-local per-account boolean consent store (off unless explicitly enabled), fenced per account
 * against removal races (#3623). Each account id is one key in the [fileName] preferences file.
 */
internal class PerAccountConsentPreferences(
    context: Context,
    private val fileName: String,
    private val accountPresent: (String) -> Boolean,
) {
    private val preferences by lazy {
        context.getSharedPreferences(fileName, Context.MODE_PRIVATE)
    }
    private val choices by lazy {
        MutableStateFlow(preferences.all.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }.toMap())
    }
    val state by lazy { choices.asStateFlow() }
    private val consentRevisions = mutableMapOf<String, Long>()
    private val pendingCounts = mutableMapOf<String, Int>()
    private val pendingAccounts = MutableStateFlow<Set<String>>(emptySet())

    /** Accounts with an in-flight [setEnabled] save so reopened settings screens keep their row locked. */
    val savingAccounts: StateFlow<Set<String>> = pendingAccounts.asStateFlow()

    /** True only when [accountId] has explicitly opted in. */
    fun enabled(accountId: String): Boolean = choices.value[accountId] == true

    /** Fences a removed profile's in-flight write and deletes its choice without touching other profiles. */
    fun removeAccount(accountId: String) {
        synchronized(this) {
            bumpRevisionLocked(accountId)
            choices.value = choices.value - accountId
            preferences.edit().remove(accountId).apply()
        }
    }

    /** Account removal revokes consent immediately and prunes stale device-local preferences. */
    fun retainAccounts(accountIds: Collection<String>): Set<String> =
        synchronized(this) {
            val keep = accountIds.toSet()
            val removed = choices.value.keys - keep
            (choices.value.keys + consentRevisions.keys - keep).forEach(::bumpRevisionLocked)
            choices.value = choices.value.filterKeys { it in keep }
            preferences.edit().also { editor -> removed.forEach(editor::remove) }.apply()
            removed
        }

    /** Revokes immediately and persists asynchronously independently of the settings screen lifetime. */
    fun revoke(accountId: String) {
        synchronized(this) {
            if (!accountPresent(accountId)) return
            bumpRevisionLocked(accountId)
            choices.value = choices.value + (accountId to false)
            preferences.edit().putBoolean(accountId, false).apply()
        }
    }

    /**
     * Persists [enabled] for [accountId] on the IO dispatcher. Once started, the revision-checked commit runs under
     * [NonCancellable] so leaving the settings screen cannot silently drop an opt-in (#5264). Returns false when a
     * newer change or removal superseded this call, the account is gone, or the commit failed (the previous value is
     * restored); disabling is applied to the in-memory state before the write so it is never delayed.
     */
    suspend fun setEnabled(
        accountId: String,
        enabled: Boolean,
    ): Boolean {
        val revision =
            synchronized(this) {
                val next = bumpRevisionLocked(accountId)
                pendingCounts[accountId] = (pendingCounts[accountId] ?: 0) + 1
                pendingAccounts.value = pendingCounts.keys.toSet()
                next
            }
        var released = false
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                synchronized(this@PerAccountConsentPreferences) {
                    try {
                        if (!accountPresent(accountId) || consentRevisions[accountId] != revision) {
                            return@synchronized false
                        }
                        val previous = enabled(accountId)
                        if (!enabled) choices.value = choices.value + (accountId to false)
                        val saved = preferences.edit().putBoolean(accountId, enabled).commit()
                        val committedValue = if (saved) enabled else previous
                        if (!saved) preferences.edit().putBoolean(accountId, previous).apply()
                        choices.value = choices.value + (accountId to committedValue)
                        saved
                    } finally {
                        releasePendingLocked(accountId)
                        released = true
                    }
                }
            }
        } finally {
            if (!released) {
                synchronized(this) { releasePendingLocked(accountId) }
            }
        }
    }

    private fun releasePendingLocked(accountId: String) {
        val remaining = (pendingCounts[accountId] ?: 1) - 1
        if (remaining <= 0) pendingCounts.remove(accountId) else pendingCounts[accountId] = remaining
        pendingAccounts.value = pendingCounts.keys.toSet()
    }

    private fun bumpRevisionLocked(accountId: String): Long {
        val next = (consentRevisions[accountId] ?: 0L) + 1L
        consentRevisions[accountId] = next
        return next
    }
}

/** Builds the per-account consent store behind the inline image preview setting. */
internal fun publicJpegPreviewPreferences(
    context: Context,
    accountPresent: (String) -> Boolean,
) = PerAccountConsentPreferences(context, PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, accountPresent)

/** Builds the per-account consent store behind the automatically load remote GIFs setting. */
internal fun remoteGiphyAutoLoadPreferences(
    context: Context,
    accountPresent: (String) -> Boolean,
) = PerAccountConsentPreferences(context, REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME, accountPresent)
