package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.normalizedLowerHex
import dev.ipf.whitenoise.android.state.normalizedTrimmed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** A bounded set of portable notification vibration choices. */
enum class ConversationVibrationPattern(
    internal val channelToken: String,
    internal val waveform: LongArray?,
) {
    SYSTEM_DEFAULT("default", null),
    SHORT("short", longArrayOf(VIBRATION_START_DELAY_MS, SHORT_PULSE_MS)),
    DOUBLE("double", longArrayOf(VIBRATION_START_DELAY_MS, SHORT_PULSE_MS, BETWEEN_PULSES_DELAY_MS, SHORT_PULSE_MS)),
    LONG("long", longArrayOf(VIBRATION_START_DELAY_MS, LONG_PULSE_MS)),
}

/** Device-local, per-account/per-conversation vibration selection. */
class ConversationVibrationPreferences(
    context: Context,
    providedPreferences: SharedPreferences? = null,
) {
    private val preferences by lazy {
        providedPreferences ?: context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    private val _state by lazy { MutableStateFlow(readSelections(preferences).overrides()) }
    val state: StateFlow<Map<String, ConversationVibrationPattern>> by lazy { _state.asStateFlow() }

    /** Includes explicit defaults that are omitted from the effective override map. */
    internal fun revision(): Long = selectionRevision.get()

    /** The effective choice when the operating system prepares a conversation channel. */
    fun pattern(
        accountRef: String,
        groupIdHex: String,
    ): ConversationVibrationPattern {
        val saved = explicitPattern(accountRef, groupIdHex)
        return saved ?: ConversationVibrationPattern.SYSTEM_DEFAULT
    }

    /** The saved choice, including an explicit System default reset. */
    internal fun explicitPattern(
        accountRef: String,
        groupIdHex: String,
    ): ConversationVibrationPattern? {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return null
        return readSelections(preferences)[key]
    }

    /** Saves an explicit choice, including System default, for this conversation. */
    fun setPattern(
        accountRef: String,
        groupIdHex: String,
        pattern: ConversationVibrationPattern,
    ) {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            val current = readSelections(preferences)
            // An explicit reset on a successor outranks any earlier predecessor choice.
            val updated = current + (key to pattern)
            if (updated != current) {
                preferences.edit().putStringSet(KEY_SELECTIONS, encodeSelections(updated)).apply()
                selectionRevision.incrementAndGet()
            }
            _state.value = updated.overrides()
        }
    }

    /** Carry the selected pattern only. Android channel ownership continues to follow the current shortcut. */
    internal fun moveVibrationPattern(
        account: String,
        previousId: String,
        currentId: String,
        stillCurrent: () -> Boolean = { true },
    ) {
        val from = compositeKeyOrNull(account, previousId)
        val to = compositeKeyOrNull(account, currentId)
        if (from != null && to != null && from != to) {
            synchronized(mutationLock) {
                val previous = readSelections(preferences)
                val selections = previous.toMutableMap()
                val pattern = selections.remove(from) ?: return
                selections.putIfAbsent(to, pattern)
                if (!stillCurrent()) return
                val saved = preferences.edit().putStringSet(KEY_SELECTIONS, encodeSelections(selections)).commit()
                if (!saved) preferences.edit().putStringSet(KEY_SELECTIONS, encodeSelections(previous)).apply()
                check(saved) { "chat vibration pattern not saved" }
                selectionRevision.incrementAndGet()
                _state.value = selections.overrides()
            }
        }
    }

    fun groupIdsForAccount(accountRef: String): Set<String> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        val prefix = "$account|"
        return readSelections(preferences)
            .keys
            .mapNotNull { key ->
                key.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf(String::isNotEmpty)
            }.toSet()
    }

    /** Removes every selection belonging to an account being removed. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(mutationLock) {
            val current = readSelections(preferences)
            val updated = current.filterKeys { key -> !removeAccount(key.substringBeforeLast('|')) }
            if (updated.size != current.size) {
                val saved = preferences.edit().putStringSet(KEY_SELECTIONS, encodeSelections(updated)).commit()
                check(saved) { "vibration cleanup not saved" }
                selectionRevision.incrementAndGet()
            }
            _state.value = updated.overrides()
        }
    }

    internal companion object {
        private const val PREFERENCES_NAME = "whitenoise.conversation_vibration"
        private const val KEY_SELECTIONS = "selections"
        private const val FIELD_SEPARATOR = "\u0000"
        private val mutationLock = Any()
        private val selectionRevision = AtomicLong()

        fun compositeKeyOrNull(
            accountRef: String?,
            groupIdHex: String?,
        ): String? {
            val account = normalizedTrimmed(accountRef)
            val group = normalizedLowerHex(groupIdHex)
            return if (account != null && group != null) "$account|$group" else null
        }

        /** The UI observes only deviations from the system default. */
        private fun Map<String, ConversationVibrationPattern>.overrides(): Map<String, ConversationVibrationPattern> =
            filterValues { it != ConversationVibrationPattern.SYSTEM_DEFAULT }

        private fun encodeSelections(values: Map<String, ConversationVibrationPattern>): Set<String> =
            values.mapTo(HashSet()) { (key, pattern) -> "${pattern.name}$FIELD_SEPARATOR$key" }

        private fun readSelections(preferences: SharedPreferences): Map<String, ConversationVibrationPattern> =
            preferences
                .getStringSet(KEY_SELECTIONS, emptySet())
                .orEmpty()
                .mapNotNull { encoded ->
                    val fields = encoded.split(FIELD_SEPARATOR, limit = 2)
                    if (fields.size != 2) return@mapNotNull null
                    ConversationVibrationPattern.entries
                        .firstOrNull { it.name == fields[0] }
                        ?.let { fields[1] to it }
                }.toMap()
    }
}

private const val VIBRATION_START_DELAY_MS = 0L
private const val SHORT_PULSE_MS = 100L
private const val BETWEEN_PULSES_DELAY_MS = 100L
private const val LONG_PULSE_MS = 400L
