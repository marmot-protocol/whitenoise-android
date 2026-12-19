package dev.ipf.whitenoise.android.ui.conversation

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Outcome decided when a voice-note control asks for microphone permission. */
internal enum class VoiceMicPermissionAction {
    /** Microphone permission is already granted; recording may start immediately. */
    ALLOW_RECORDING,

    /** A permission prompt is already open; ignore duplicate overlapping taps. */
    IGNORE_IN_FLIGHT,

    /** Launch the Android runtime permission prompt. */
    LAUNCH_PROMPT,

    /** Android stopped prompting; guide the user to enable microphone access in Settings. */
    SHOW_SETTINGS_GUIDANCE,
}

/**
 * Tracks one composer's in-flight and permanently-denied microphone permission state so a denial or
 * failed launch never locks out voice-note controls for the rest of the chat session.
 */
internal class VoiceMicPermissionRequestState {
    /** True only while a system permission request is actively awaiting its result callback. */
    var inFlight: Boolean = false
        private set

    /** True after Android denied `RECORD_AUDIO` with `shouldShowRequestPermissionRationale == false`. */
    var deniedWithoutRationale: Boolean = false
        private set

    /** Decides the next action for a voice-note tap and marks [inFlight] when launching a prompt. */
    fun onRecordAttempt(
        hasPermission: Boolean,
        canShowRationale: Boolean,
    ): VoiceMicPermissionAction =
        when {
            hasPermission -> {
                inFlight = false
                deniedWithoutRationale = false
                VoiceMicPermissionAction.ALLOW_RECORDING
            }
            inFlight -> VoiceMicPermissionAction.IGNORE_IN_FLIGHT
            deniedWithoutRationale && !canShowRationale -> VoiceMicPermissionAction.SHOW_SETTINGS_GUIDANCE
            else -> {
                inFlight = true
                VoiceMicPermissionAction.LAUNCH_PROMPT
            }
        }

    /** Clears [inFlight] when the system dialog answers and returns whether Settings guidance is needed. */
    fun onPermissionResult(
        granted: Boolean,
        canShowRationale: Boolean,
    ): Boolean {
        inFlight = false
        deniedWithoutRationale = !granted && !canShowRationale
        return deniedWithoutRationale
    }

    /** Clears [inFlight] if launching the system permission activity threw before showing a dialog. */
    fun onLaunchFailed() {
        inFlight = false
    }
}

/**
 * Shared microphone-permission gate for all voice-note controls in a chat. Clears its in-flight
 * flag after every result or launch failure, retries when Android can still prompt, and shows
 * Settings recovery guidance once Android stops prompting.
 */
@Composable
internal fun rememberVoiceMicPermissionGate(
    appState: WhiteNoiseAppState,
    context: Context,
): () -> Boolean =
    rememberVoiceMicPermissionGate(
        hasPermission = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        canShowRationale = {
            context.findHostActivity()?.let { activity ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
            } ?: true
        },
        onDeniedRetryable = { appState.present(R.string.voice_message_permission_denied) },
        onDeniedOpenSettings = {
            appState.present(
                R.string.voice_message_permission_denied,
                R.string.dictation_permission_denied_permanently,
            )
        },
    )

/** Testable Compose hook wiring [VoiceMicPermissionRequestState] to [ActivityResultContracts.RequestPermission]. */
@Composable
internal fun rememberVoiceMicPermissionGate(
    hasPermission: () -> Boolean,
    canShowRationale: () -> Boolean,
    onDeniedRetryable: () -> Unit,
    onDeniedOpenSettings: () -> Unit,
): () -> Boolean {
    val state = remember { VoiceMicPermissionRequestState() }
    val currentHasPermission = rememberUpdatedState(hasPermission)
    val currentCanShowRationale = rememberUpdatedState(canShowRationale)
    val currentOnDeniedRetryable = rememberUpdatedState(onDeniedRetryable)
    val currentOnDeniedOpenSettings = rememberUpdatedState(onDeniedOpenSettings)
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val permanentlyDenied =
                state.onPermissionResult(
                    granted = granted,
                    canShowRationale = currentCanShowRationale.value(),
                )
            if (!granted) {
                if (permanentlyDenied) {
                    currentOnDeniedOpenSettings.value()
                } else {
                    currentOnDeniedRetryable.value()
                }
            }
        }
    return remember(launcher, state) {
        {
            when (
                state.onRecordAttempt(
                    hasPermission = currentHasPermission.value(),
                    canShowRationale = currentCanShowRationale.value(),
                )
            ) {
                VoiceMicPermissionAction.ALLOW_RECORDING -> true
                VoiceMicPermissionAction.IGNORE_IN_FLIGHT -> false
                VoiceMicPermissionAction.SHOW_SETTINGS_GUIDANCE -> {
                    currentOnDeniedOpenSettings.value()
                    false
                }
                VoiceMicPermissionAction.LAUNCH_PROMPT -> {
                    var launched = false
                    try {
                        launcher.launch(Manifest.permission.RECORD_AUDIO)
                        launched = true
                    } catch (_: ActivityNotFoundException) {
                        state.onLaunchFailed()
                        currentOnDeniedOpenSettings.value()
                    } finally {
                        if (!launched) state.onLaunchFailed()
                    }
                    false
                }
            }
        }
    }
}

/** Walks [ContextWrapper] layers to locate the host [Activity] for rationale checks. */
private tailrec fun Context.findHostActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findHostActivity()
        else -> null
    }
