package dev.ipf.whitenoise.android.state

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.pm.PackageInfoCompat
import dev.ipf.whitenoise.android.audio.ConversationDictationCallerAudioRequirement
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice
import dev.ipf.whitenoise.android.audio.conversationDictationRecognitionServiceComponent
import dev.ipf.whitenoise.android.audio.speechProviderInstallation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class ConversationDictationPreferenceState(
    val finishAfterSilenceMillis: Long?,
    val silenceDeliveryMode: ConversationDictationDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
    val recognitionServiceOverride: ComponentName? = null,
    val providerSelection: ConversationDictationProviderChoice? = null,
    val pauseOtherAudio: Boolean = true,
    /**
     * Received voice messages are transcribed on this device as soon as their audio is local. Null means the person
     * has not chosen: transcription then follows whether verified Offline Speech to Text is ready.
     */
    val transcribeVoiceMessages: Boolean? = null,
)

/** Local-only endpointing and result behavior for composer dictation. */
internal class ConversationDictationPreferences(
    private val context: Context,
    providedPreferences: SharedPreferences? = null,
) {
    // Opened on first use as well: opening a file starts its load, and app state is built before the first frame.
    private val preferences by lazy {
        providedPreferences ?: context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    // Read on first use: app state is built on the main thread before the first frame, which never shows this.
    private val _state by lazy { MutableStateFlow(readState()) }
    val state: StateFlow<ConversationDictationPreferenceState> by lazy { _state.asStateFlow() }

    /** Returns the immutable values that a newly created dictation target must capture. */
    fun current(): ConversationDictationPreferenceState = readState().also { _state.value = it }

    /**
     * Persists the chosen dictation provider together with its installed signing-certificate digest,
     * or clears the selection when [value] is null. Refuses non-null choices with no readable single
     * signer digest rather than storing an unverified record.
     */
    fun setProviderSelection(value: ConversationDictationProviderChoice?) {
        val stored =
            if (value == null) {
                null
            } else {
                val signer =
                    value.signerSha256?.takeIf(String::isNotBlank)
                        ?: context.packageManager.speechProviderInstallation(value.packageName)?.signer
                val verifiedSigner = signer?.takeIf(String::isNotBlank) ?: return
                value.copy(
                    callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                    signerSha256 = verifiedSigner,
                )
            }
        update(current().copy(providerSelection = stored, recognitionServiceOverride = stored?.service))
    }

    /** Persists manual finish for null/unsupported values or one of the supported silence thresholds. */
    fun setFinishAfterSilenceMillis(value: Long?) {
        val normalized = value?.takeIf(ALLOWED_SILENCE_MILLIS::contains)
        if (current().finishAfterSilenceMillis == normalized) return
        update(current().copy(finishAfterSilenceMillis = normalized))
    }

    /**
     * Persists what automatic completion does with the transcript.
     *
     * Only silence-triggered completion reads this. An explicit Paste or Send always carries its own
     * choice, so this can never override a button someone pressed.
     */
    fun setSilenceDeliveryMode(value: ConversationDictationDeliveryMode) {
        if (current().silenceDeliveryMode == value) return
        update(current().copy(silenceDeliveryMode = value))
    }

    /** Controls cooperative external media only; White Noise playback always pauses for capture safety. */
    fun setPauseOtherAudio(value: Boolean) {
        if (current().pauseOtherAudio == value) return
        update(current().copy(pauseOtherAudio = value))
    }

    fun setTranscribeVoiceMessages(value: Boolean) {
        if (current().transcribeVoiceMessages == value) return
        update(current().copy(transcribeVoiceMessages = value))
    }

    /** Persists an explicit service identity, or clears it to follow Android's system default. */
    fun setRecognitionServiceOverride(value: ComponentName?) {
        val selection =
            value?.let { component ->
                runCatching {
                    ConversationDictationProviderChoice(
                        packageName = component.packageName,
                        versionCode =
                            PackageInfoCompat.getLongVersionCode(
                                context.packageManager.getPackageInfo(component.packageName, 0),
                            ),
                        appName = component.packageName,
                        engineName = component.className,
                        service = component,
                    )
                }.getOrNull()
            }
        setProviderSelection(selection)
    }

    /** Publishes and persists both fields as one coherent preference snapshot. */
    private fun update(value: ConversationDictationPreferenceState) {
        _state.value = value
        preferences
            .edit()
            .putLong(KEY_FINISH_AFTER_SILENCE, value.finishAfterSilenceMillis ?: MANUAL_FINISH)
            .putString(KEY_SILENCE_DELIVERY_MODE, value.silenceDeliveryMode.name)
            .putBoolean(KEY_PAUSE_OTHER_AUDIO, value.pauseOtherAudio)
            .apply {
                // An unset choice stays unset, so an unrelated write never turns the default into a decision.
                value.transcribeVoiceMessages?.let { putBoolean(KEY_TRANSCRIBE_VOICE_MESSAGES, it) }
                    ?: remove(KEY_TRANSCRIBE_VOICE_MESSAGES)
            }
            // The old key governed every completion, including the ones a person ended by hand.
            // Dropping it on the first write keeps an upgrade from acting on a choice made under
            // those wider rules, so the narrower setting above starts from paste.
            .remove(KEY_DELIVERY_MODE)
            .remove(KEY_RECOGNITION_SERVICE_OVERRIDE)
            .putString(KEY_PROVIDER_SELECTION, value.providerSelection?.let(::encodeSelection))
            .apply()
    }

    /**
     * Reads preferences fail-closed to manual finish and paste-into-draft.
     *
     * The pre-per-use key is never read, so an upgrade cannot carry someone's old app-wide
     * "send when finished" into a session that would act on it.
     */
    private fun readState(): ConversationDictationPreferenceState {
        val silence =
            preferences
                .getLong(KEY_FINISH_AFTER_SILENCE, MANUAL_FINISH)
                .takeIf(ALLOWED_SILENCE_MILLIS::contains)
        val silenceDelivery =
            preferences
                .getString(KEY_SILENCE_DELIVERY_MODE, null)
                ?.let { stored -> ConversationDictationDeliveryMode.entries.firstOrNull { it.name == stored } }
                ?: ConversationDictationDeliveryMode.PasteIntoDraft
        val selection = decodeSelection(preferences.getString(KEY_PROVIDER_SELECTION, null))
        val pauseOtherAudio = runCatching { preferences.getBoolean(KEY_PAUSE_OTHER_AUDIO, true) }.getOrDefault(true)
        val transcribeVoiceMessages =
            if (preferences.contains(KEY_TRANSCRIBE_VOICE_MESSAGES)) {
                runCatching { preferences.getBoolean(KEY_TRANSCRIBE_VOICE_MESSAGES, false) }.getOrDefault(false)
            } else {
                null
            }
        return ConversationDictationPreferenceState(
            silence,
            silenceDelivery,
            selection?.service,
            selection,
            pauseOtherAudio,
            transcribeVoiceMessages,
        )
    }

    /** Serializes a dictation provider choice, its component surfaces, and its pinned signer digest to JSON. */
    private fun encodeSelection(value: ConversationDictationProviderChoice): String =
        JSONObject()
            .apply {
                put("package", value.packageName)
                put("version", value.versionCode)
                put("appName", value.appName)
                put("engineName", value.engineName)
                value.service?.let { put("service", it.flattenToString()) }
                value.activity?.let { put("activity", it.flattenToString()) }
                value.keyboard?.let { put("keyboard", it.flattenToString()) }
                value.signerSha256?.takeIf(String::isNotBlank)?.let { put("signerSha256", it) }
            }.toString()

    /** Parses a persisted dictation provider JSON record, returning null if any required field or digest is invalid. */
    private fun decodeSelection(value: String?): ConversationDictationProviderChoice? =
        runCatching {
            val json = JSONObject(value ?: return@runCatching null)
            val pkg = json.getString("package")
            require(pkg.isNotBlank())
            require(json.get("version") is Int || json.get("version") is Long)
            val version = json.getLong("version")
            require(version >= 0)

            fun component(key: String): ComponentName? {
                if (!json.has(key)) return null
                return requireNotNull(conversationDictationRecognitionServiceComponent(json.getString(key))).also {
                    require(it.packageName == pkg)
                }
            }
            val service = component("service")
            val activity = component("activity")
            val keyboard = component("keyboard")
            require(service != null || activity != null || keyboard != null)
            val signerSha256 =
                if (json.has("signerSha256") && !json.isNull("signerSha256")) {
                    val raw = json.get("signerSha256")
                    require(raw is String && raw.isNotBlank())
                    raw
                } else {
                    null
                }
            ConversationDictationProviderChoice(
                packageName = pkg,
                versionCode = version,
                appName = json.getString("appName"),
                engineName = json.getString("engineName"),
                service = service,
                activity = activity,
                keyboard = keyboard,
                signerSha256 = signerSha256,
            )
        }.getOrNull()

    internal companion object {
        val ALLOWED_SILENCE_MILLIS = setOf(3_000L, 5_000L, 10_000L)
        private const val PREFERENCES_NAME = "whitenoise.composer_dictation"
        private const val KEY_FINISH_AFTER_SILENCE = "finishAfterSilenceMillis"
        private const val KEY_DELIVERY_MODE = "deliveryMode"
        private const val KEY_SILENCE_DELIVERY_MODE = "silenceDeliveryMode"
        private const val KEY_PAUSE_OTHER_AUDIO = "pauseOtherAudio"
        private const val KEY_TRANSCRIBE_VOICE_MESSAGES = "transcribeVoiceMessages"
        private const val KEY_PROVIDER_SELECTION = "providerSelection"
        private const val KEY_RECOGNITION_SERVICE_OVERRIDE = "recognitionServiceOverride"
        private const val MANUAL_FINISH = -1L
    }
}
