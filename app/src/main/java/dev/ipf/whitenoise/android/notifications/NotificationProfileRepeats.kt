package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.state.normalizedLowerHex

/** Tracks recent held-back messages per hashed account/profile/sender so repeat messages can notify. */
internal class NotificationProfileRepeats(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
) {
    private val lock = Any()

    private enum class Decision { HELD, CONSUMED, ADMITTED }

    private data class RepeatState(
        val at: Long,
        val decision: Decision,
    )

    private val entries = load()
    private val reservations = mutableMapOf<String, String>()

    fun admit(
        profileId: String,
        update: NotificationUpdateFfi,
        nowMs: Long,
        reserve: Boolean = true,
    ): Boolean {
        val senderKey = senderKey(profileId, update)
        val messageId = update.messageIdHex
        if (senderKey == null || messageId.isNullOrBlank()) return false
        val key = "$senderKey.${sha256Hex(messageId)}"
        return synchronized(lock) {
            val previous = entries[key]?.takeIf { notificationProfileRepeatOpen(it.at, nowMs) }
            if (previous != null) return@synchronized previous.decision == Decision.ADMITTED
            if (!reserve) return@synchronized false
            if (key in reservations) return@synchronized true
            val held =
                entries.entries.firstOrNull { (entry, state) ->
                    entry.startsWith("$senderKey.") &&
                        entry !in reservations.values &&
                        state.decision == Decision.HELD &&
                        notificationProfileRepeatOpen(state.at, nowMs)
                }
            if (held != null) {
                reservations[key] = held.key
                return@synchronized true
            }
            entries[key] = RepeatState(nowMs, Decision.HELD)
            persist(nowMs)
            false
        }
    }

    fun finish(
        update: NotificationUpdateFfi,
        posted: Boolean,
        nowMs: Long,
    ) {
        val messageId = update.messageIdHex?.takeIf(String::isNotBlank) ?: return
        val accountPrefix = "${sha256Hex(update.accountRef)}."
        val messageSuffix = ".${sha256Hex(messageId)}"
        synchronized(lock) {
            val matching = reservations.keys.filter { it.startsWith(accountPrefix) && it.endsWith(messageSuffix) }
            matching.forEach { key ->
                val heldKey = reservations.remove(key)
                if (posted && heldKey != null) {
                    entries[heldKey]?.let { entries[heldKey] = it.copy(decision = Decision.CONSUMED) }
                    entries[key] = RepeatState(nowMs, Decision.ADMITTED)
                }
            }
            if (posted && matching.isNotEmpty()) persist(nowMs)
        }
    }

    private fun persist(nowMs: Long) {
        entries.entries.removeAll { !notificationProfileRepeatOpen(it.value.at, nowMs) }
        while (entries.size > MAX_ENTRIES) entries.remove(entries.minBy { it.value.at }.key)
        val editor = preferences.edit().clear()
        entries.forEach { (entry, state) -> editor.putString(entry, "${state.at}:${state.decision.name}") }
        runCatching { editor.apply() }
    }

    fun retainAccounts(accountRefs: Collection<String>) {
        val prefixes = accountRefs.map { "${sha256Hex(it)}." }
        synchronized(lock) {
            reservations.keys.removeAll { key -> prefixes.none(key::startsWith) }
            val removed = entries.keys.filter { key -> prefixes.none(key::startsWith) }
            if (removed.isEmpty()) return
            removed.forEach(entries::remove)
            val editor = preferences.edit()
            removed.forEach(editor::remove)
            runCatching { editor.apply() }
        }
    }

    private fun load(): MutableMap<String, RepeatState> {
        val now = System.currentTimeMillis()
        val recent = HashMap<String, RepeatState>()
        runCatching { preferences.all }.getOrNull().orEmpty().forEach { (key, value) ->
            val fields = (value as? String)?.split(':', limit = 2) ?: return@forEach
            val at = fields.firstOrNull()?.toLongOrNull()
            val decision = Decision.entries.firstOrNull { it.name == fields.getOrNull(1) }
            if (at != null && decision != null && notificationProfileRepeatOpen(at, now)) {
                recent[key] = RepeatState(at, decision)
            }
        }
        return recent
    }

    private fun senderKey(
        profileId: String,
        update: NotificationUpdateFfi,
    ): String? {
        val sender = normalizedLowerHex(update.sender.accountIdHex)
        return if (sender != null && update.accountRef.isNotEmpty()) {
            "${sha256Hex(update.accountRef)}.${sha256Hex(profileId)}.${sha256Hex(sender)}"
        } else {
            null
        }
    }

    companion object {
        const val PREFERENCES_NAME = "whitenoise.notification_profile_repeats"
        private const val MAX_ENTRIES = 64
    }
}

internal const val NOTIFICATION_PROFILE_REPEAT_WINDOW_MS = 3L * 60L * 1_000L

internal fun notificationProfileRepeatOpen(
    heldAtMs: Long?,
    nowMs: Long,
): Boolean = heldAtMs != null && nowMs >= heldAtMs && nowMs - heldAtMs < NOTIFICATION_PROFILE_REPEAT_WINDOW_MS
