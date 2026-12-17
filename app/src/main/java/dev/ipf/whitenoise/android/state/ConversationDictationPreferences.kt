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
    val transcribeVoiceMessages: Boolean? = null,
)

/** Local-only endpointing and result behavior for composer dictation. */
internal class ConversationDictationPreferences(
    private val context: Context,
    providedPreferences: SharedPreferences? = null,
) {
    private val preferences by lazy {
        providedPreferences ?: context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    private val _state by lazy { MutableStateFlow(readState()) }
    val state: StateFlow<ConversationDictationPreferenceState> by lazy { _state.asStateFlow() }

    fun current(): ConversationDictationPreferenceState = readState().also { _state.value = it }

    fun setProviderSelection(value: ConversationDictationProviderChoice?) {
        val stored =
            value?.let { choice ->
                val signer =
                    choice.signerSha256?.takeIf(String::isNotBlank)
                        ?: context.packageManager.speechProviderInstallation(choice.packageName)?.signer
                val verified = signer?.takeIf(String::isNotBlank) ?: return
                choice.copy(
                    callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                    signerSha256 = verified,
                )
            }
        update(current().copy(providerSelection = stored, recognitionServiceOverride = stored?.service))
    }

    fun setFinishAfterSilenceMillis(value: Long?) {
        val normalized = value?.takeIf(ALLOWED_SILENCE_MILLIS::contains)
        if (current().finishAfterSilenceMillis != normalized) {
            update(current().copy(finishAfterSilenceMillis = normalized))
        }
    }

    fun setSilenceDeliveryMode(value: ConversationDictationDeliveryMode) {
        if (current().silenceDeliveryMode != value) update(current().copy(silenceDeliveryMode = value))
    }

    fun setPauseOtherAudio(value: Boolean) {
        if (current().pauseOtherAudio != value) update(current().copy(pauseOtherAudio = value))
    }

    fun setTranscribeVoiceMessages(value: Boolean) {
        if (current().transcribeVoiceMessages != value) update(current().copy(transcribeVoiceMessages = value))
    }

    fun setRecognitionServiceOverride(value: ComponentName?) {
        val selection =
            value?.let { component ->
                runCatching {
                    val info = context.packageManager.getPackageInfo(component.packageName, 0)
                    ConversationDictationProviderChoice(
                        packageName = component.packageName,
                        versionCode = PackageInfoCompat.getLongVersionCode(info),
                        appName = component.packageName,
                        engineName = component.className,
                        service = component,
                    )
                }.getOrNull()
            }
        setProviderSelection(selection)
    }

    private fun update(value: ConversationDictationPreferenceState) {
        _state.value = value
        preferences
            .edit()
            .putLong(KEY_FINISH_AFTER_SILENCE, value.finishAfterSilenceMillis ?: MANUAL_FINISH)
            .putString(KEY_SILENCE_DELIVERY_MODE, value.silenceDeliveryMode.name)
            .putBoolean(KEY_PAUSE_OTHER_AUDIO, value.pauseOtherAudio)
            .apply {
                value.transcribeVoiceMessages?.let { putBoolean(KEY_TRANSCRIBE_VOICE_MESSAGES, it) }
                    ?: remove(KEY_TRANSCRIBE_VOICE_MESSAGES)
            }.remove(KEY_DELIVERY_MODE)
            .remove(KEY_RECOGNITION_SERVICE_OVERRIDE)
            .putString(KEY_PROVIDER_SELECTION, value.providerSelection?.let(::encodeSelection))
            .apply()
    }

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
        val pauseOtherAudio = readPrefSafe(true) { preferences.getBoolean(KEY_PAUSE_OTHER_AUDIO, true) }
        val transcribeVoiceMessages =
            if (preferences.contains(KEY_TRANSCRIBE_VOICE_MESSAGES)) {
                readPrefSafe(false) { preferences.getBoolean(KEY_TRANSCRIBE_VOICE_MESSAGES, false) }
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

    private fun decodeSelection(value: String?): ConversationDictationProviderChoice? =
        runCatching {
            val json = JSONObject(value ?: return@runCatching null)
            val pkg = json.getString("package").also { require(it.isNotBlank()) }
            require(json.get("version") is Int || json.get("version") is Long)
            val version = json.getLong("version").also { require(it >= 0) }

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
                    (json.get("signerSha256") as? String)?.takeIf(String::isNotBlank) ?: error("invalid signer")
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
