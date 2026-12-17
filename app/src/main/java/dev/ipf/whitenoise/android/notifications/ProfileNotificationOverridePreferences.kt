package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.state.CommittedPreferenceSnapshot
import dev.ipf.whitenoise.android.state.restoreStringValues
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

internal enum class ProfileNotificationMode { DEFAULT, MUTED, CUSTOM }

internal data class ProfileNotificationOverride(
    val mode: ProfileNotificationMode = ProfileNotificationMode.DEFAULT,
    val vibration: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
)

/** Hashed account/author notification overrides shared by UI and background notification entry points. */
internal class ProfileNotificationOverridePreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
) {
    private val revision = MutableStateFlow(0L)
    val state = revision.asStateFlow()

    fun get(
        accountRef: String?,
        author: String?,
    ): ProfileNotificationOverride {
        val key = key(accountRef, author) ?: return ProfileNotificationOverride()
        val fields = committed.read(preferences)[key]?.split('|').orEmpty()
        return ProfileNotificationOverride(
            mode =
                ProfileNotificationMode.entries.firstOrNull { it.name == fields.getOrNull(0) }
                    ?: ProfileNotificationMode.DEFAULT,
            vibration =
                ConversationVibrationPattern.entries.firstOrNull { it.name == fields.getOrNull(1) }
                    ?: ConversationVibrationPattern.SYSTEM_DEFAULT,
        )
    }

    fun hasChoice(
        accountRef: String,
        author: String,
    ): Boolean = key(accountRef, author)?.let(committed.read(preferences)::containsKey) == true

    fun set(
        accountRef: String,
        author: String,
        selection: ProfileNotificationOverride,
        canWrite: () -> Boolean = { true },
    ): Boolean =
        synchronized(mutationLock) {
            if (!canWrite()) return@synchronized false
            val key = key(accountRef, author) ?: return@synchronized false
            val previous = preferences.getString(key, null)
            committed.loadLocked(preferences)
            val saved = preferences.edit().putString(key, "${selection.mode.name}|${selection.vibration.name}").commit()
            publishOrRestore(saved, mapOf(key to previous))
        }

    fun clearAccount(accountRef: String): Boolean {
        val prefix = accountPrefix(accountRef)
        return removeMatchingKeys(skipEmpty = false) { it.startsWith(prefix) }
    }

    fun retainAccounts(
        accountRefs: Collection<String>,
        canRetain: () -> Boolean = { true },
    ): Boolean {
        val retained = accountRefs.map(::accountPrefix).toSet()
        return removeMatchingKeys(skipEmpty = true, canRun = canRetain) { key -> retained.none(key::startsWith) }
    }

    private fun removeMatchingKeys(
        skipEmpty: Boolean,
        canRun: () -> Boolean = { true },
        predicate: (String) -> Boolean,
    ): Boolean =
        synchronized(mutationLock) {
            if (!canRun()) return@synchronized true
            val previous =
                preferences.all.keys
                    .filter(predicate)
                    .associateWith { preferences.getString(it, null) }
            if (skipEmpty && previous.isEmpty()) return@synchronized true
            committed.loadLocked(preferences)
            val editor = preferences.edit()
            previous.keys.forEach(editor::remove)
            val saved =
                runCatching { editor.commit() }.getOrElse { error ->
                    runCatching { preferences.restoreStringValues(previous) }
                    throw error
                }
            publishOrRestore(saved, previous)
        }

    private fun publishOrRestore(
        saved: Boolean,
        previous: Map<String, String?>,
    ): Boolean {
        if (saved) {
            committed.publishLocked(preferences)
            revision.value += 1
        } else {
            preferences.restoreStringValues(previous)
        }
        return saved
    }

    fun isMuted(update: NotificationUpdateFfi): Boolean {
        val author = profileNotificationAuthor(update) ?: return false
        return get(update.accountRef, author).mode == ProfileNotificationMode.MUTED
    }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.profile_notification_overrides"
        private val mutationLock = Any()
        private val committed = CommittedPreferenceSnapshot(mutationLock) { true }
        private val authorPattern = Regex("[0-9a-f]{64}")

        fun normalizedAuthor(author: String?): String? = author?.lowercase(Locale.ROOT)?.takeIf(authorPattern::matches)

        fun key(
            accountRef: String?,
            author: String?,
        ): String? {
            val account = accountRef?.takeIf { it.isNotBlank() && it == it.trim() }
            val identity = normalizedAuthor(author)
            return if (account != null && identity != null) accountPrefix(account) + sha256Hex(identity) else null
        }

        private fun accountPrefix(account: String): String = "${sha256Hex(account)}."
    }
}

internal fun profileNotificationAuthor(update: NotificationUpdateFfi): String? =
    when {
        update.trigger != NotificationTriggerFfi.NEW_MESSAGE || update.isFromSelf -> null
        LocalNotificationFormatter.isReaction(update) -> null
        else -> ProfileNotificationOverridePreferences.normalizedAuthor(update.sender.accountIdHex)
    }

internal fun profileNotificationSoundAuthor(update: NotificationUpdateFfi): String? =
    when {
        update.isFromSelf || update.sender.accountIdHex.equals(update.accountIdHex, ignoreCase = true) -> null
        update.trigger == NotificationTriggerFfi.NEW_MESSAGE -> profileNotificationAuthor(update)
        update.trigger in EVENT_SOUND_TRIGGERS ->
            ProfileNotificationOverridePreferences.normalizedAuthor(update.sender.accountIdHex)
        else -> null
    }

private val EVENT_SOUND_TRIGGERS =
    setOf(
        NotificationTriggerFfi.GROUP_INVITE,
        NotificationTriggerFfi.MADE_ADMIN,
        NotificationTriggerFfi.REMOVED_AS_ADMIN,
        NotificationTriggerFfi.REMOVED_FROM_GROUP,
    )
