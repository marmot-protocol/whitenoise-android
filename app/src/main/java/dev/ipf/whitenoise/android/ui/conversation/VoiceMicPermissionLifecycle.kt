package dev.ipf.whitenoise.android.ui.conversation

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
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
import dev.ipf.whitenoise.android.ui.findActivity

/** Outcome decided when a voice-note control asks for microphone permission. */
internal enum class VoiceMicPermissionAction {
    /** Microphone permission is already granted; recording may start immediately. */
    ALLOW_RECORDING,

    /** A permission prompt is already open; ignore duplicate overlapping taps. */
    IGNORE_IN_FLIGHT,

    /** Launch the Android runtime permission prompt. */
    LAUNCH_PROMPT,
}

/** Classification of a completed microphone permission request. */
internal enum class VoiceMicPermissionResult {
    /** Microphone permission was granted. */
    GRANTED,

    /** The system dialog was interrupted or dismissed without a grant decision (empty result). */
    CANCELLED,

    /** The user denied the request while Android can still show the runtime prompt. */
    DENIED_RETRYABLE,

    /** Android denied the request and will no longer show a rationale prompt; guide to Settings. */
    DENIED_OPEN_SETTINGS,
}

/**
 * Tracks one composer's in-flight microphone permission request so a denial, cancellation, or
 * failed launch never locks out voice-note controls for the rest of the chat session.
 *
 * Android remains the single source of truth for whether a runtime prompt can appear: every new
 * attempt while `!hasPermission && !inFlight` launches the request so dismissing the first prompt
 * or switching Settings back to "Ask every time" recovers without reopening the chat.
 */
internal class VoiceMicPermissionRequestState {
    /** True only while a system permission request is actively awaiting its result callback. */
    var inFlight: Boolean = false
        private set

    /** Decides the next action for a voice-note tap and marks [inFlight] when launching a prompt. */
    fun onRecordAttempt(hasPermission: Boolean): VoiceMicPermissionAction =
        when {
            hasPermission -> {
                inFlight = false
                VoiceMicPermissionAction.ALLOW_RECORDING
            }
            inFlight -> VoiceMicPermissionAction.IGNORE_IN_FLIGHT
            else -> {
                inFlight = true
                VoiceMicPermissionAction.LAUNCH_PROMPT
            }
        }

    /** Clears [inFlight] when the system dialog answers and classifies the outcome. */
    fun onPermissionResult(
        grants: Map<String, Boolean>,
        canShowRationale: Boolean,
    ): VoiceMicPermissionResult {
        inFlight = false
        val decision = grants[Manifest.permission.RECORD_AUDIO]
        return when {
            decision == true -> VoiceMicPermissionResult.GRANTED
            decision == null -> VoiceMicPermissionResult.CANCELLED
            canShowRationale -> VoiceMicPermissionResult.DENIED_RETRYABLE
            else -> VoiceMicPermissionResult.DENIED_OPEN_SETTINGS
        }
    }

    /** Clears [inFlight] if launching the system permission activity threw before showing a dialog. */
    fun onLaunchFailed() {
        inFlight = false
    }
}

/**
 * Shared microphone-permission gate for all voice-note controls in a chat. Clears its in-flight
 * flag after every result or launch failure, retries through Android when permission is missing,
 * shows Settings guidance when Android reports a non-rationale denial, and drops stale notices
 * after [isCurrent] becomes false.
 */
@Composable
internal fun rememberVoiceMicPermissionGate(
    appState: WhiteNoiseAppState,
    context: Context,
    isCurrent: () -> Boolean,
): () -> Boolean =
    rememberVoiceMicPermissionGate(
        hasPermission = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        canShowRationale = {
            context.findActivity()?.let { activity ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
            } ?: true
        },
        isCurrent = isCurrent,
        onDeniedRetryable = { appState.present(R.string.voice_message_permission_denied) },
        onDeniedOpenSettings = {
            appState.present(
                R.string.voice_message_permission_denied,
                R.string.dictation_permission_denied_permanently,
            )
        },
    )

/**
 * Testable Compose hook wiring [VoiceMicPermissionRequestState] to
 * [ActivityResultContracts.RequestMultiplePermissions] so empty/cancelled results stay distinct
 * from explicit denials.
 */
@Suppress("LongParameterList") // Permission checks, owner guard, and two denial recovery notices.
@Composable
internal fun rememberVoiceMicPermissionGate(
    hasPermission: () -> Boolean,
    canShowRationale: () -> Boolean,
    isCurrent: () -> Boolean = { true },
    onDeniedRetryable: () -> Unit,
    onDeniedOpenSettings: () -> Unit,
): () -> Boolean {
    val state = remember { VoiceMicPermissionRequestState() }
    val currentHasPermission = rememberUpdatedState(hasPermission)
    val currentCanShowRationale = rememberUpdatedState(canShowRationale)
    val currentIsCurrent = rememberUpdatedState(isCurrent)
    val currentOnDeniedRetryable = rememberUpdatedState(onDeniedRetryable)
    val currentOnDeniedOpenSettings = rememberUpdatedState(onDeniedOpenSettings)
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val outcome =
                state.onPermissionResult(
                    grants = grants,
                    canShowRationale = currentCanShowRationale.value(),
                )
            if (!currentIsCurrent.value()) return@rememberLauncherForActivityResult
            when (outcome) {
                VoiceMicPermissionResult.GRANTED -> Unit
                VoiceMicPermissionResult.CANCELLED,
                VoiceMicPermissionResult.DENIED_RETRYABLE,
                -> currentOnDeniedRetryable.value()
                VoiceMicPermissionResult.DENIED_OPEN_SETTINGS -> currentOnDeniedOpenSettings.value()
            }
        }
    return remember(launcher, state) {
        {
            when (state.onRecordAttempt(hasPermission = currentHasPermission.value())) {
                VoiceMicPermissionAction.ALLOW_RECORDING -> true
                VoiceMicPermissionAction.IGNORE_IN_FLIGHT -> false
                VoiceMicPermissionAction.LAUNCH_PROMPT -> {
                    var launched = false
                    var launchUnavailable = false
                    try {
                        launcher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                        launched = true
                    } catch (_: ActivityNotFoundException) {
                        launchUnavailable = true
                    } finally {
                        if (!launched) state.onLaunchFailed()
                    }
                    if (launchUnavailable && currentIsCurrent.value()) {
                        currentOnDeniedOpenSettings.value()
                    }
                    false
                }
            }
        }
    }
}
