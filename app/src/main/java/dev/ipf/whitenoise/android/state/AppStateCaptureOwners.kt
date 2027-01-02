package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceNoteForegroundService
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.VoiceNoteSessionOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingSaveException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The process-level microphone owners, dictation and voice notes, share account and chat teardown here so neither
 * can outlive a signed-out account or a chat the account left.
 */

/** Builds the voice-note owner: recorders run on an app scope and drafts live in private no-backup storage. */
internal fun WhiteNoiseAppState.createVoiceNoteSessionOwner(): VoiceNoteSessionOwner {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    return VoiceNoteSessionOwner(
        store = voiceDraftEvictions.draftStore,
        newController = { _, hooks ->
            VoiceRecordingController(
                context = appContext,
                outputDirectory = hooks.outputDirectory,
                scope = scope,
                onPermissionRequest = hooks.onPermissionRequest,
                onRecordingStarted = hooks.onRecordingStarted,
                onRecordingComplete = hooks.onRecordingComplete,
                afterHeldRelease = {
                    hooks.onReleasedRecordingComplete.takeIf { voiceNotePreferences.sendHeldOnRelease }
                },
                onError = hooks.onError,
                // Read at record-start so a media-quality change applies to the next clip.
                bitrateProvider = { mediaQuality.audioBitrateBps },
                microphoneCaptures = microphoneCaptureCoordinator,
                onAutomaticStop = hooks.onAutomaticStop,
            )
        },
        presentError = { error -> presentVoiceRecordingFailure(error) },
        presentElsewhere = { present(R.string.voice_recording_elsewhere) },
        hasMicrophonePermission = {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        startForeground = { VoiceNoteForegroundService.start(appContext, it) },
        scope = scope,
    )
}

/** Stops both microphone owners while the account's local data is still available. */
internal fun WhiteNoiseAppState.stopCaptureOwners(account: String) {
    conversationDictation.onAccountUnavailable(account)
    voiceNotes.stopAccountCapture(account)
}

/** Sign-out stops capture and retires the account's voice drafts, returning whether deletion succeeded. */
internal suspend fun WhiteNoiseAppState.releaseCaptureOwners(account: String): Boolean {
    stopCaptureOwners(account)
    return purgeCaptureDrafts(account, recordRetryOnFailure = true)
}

/** Account teardown forgets the account's outgoing drafts, and its eviction requests once its voice files are gone. */
private suspend fun WhiteNoiseAppState.purgeCaptureDrafts(
    account: String,
    recordRetryOnFailure: Boolean = false,
): Boolean {
    outgoingDrafts.forgetAccount(account)
    val purged = voiceNotes.purgeAccountDrafts(account)
    if (purged) {
        voiceDraftEvictions.completeAccount(account)
    } else if (recordRetryOnFailure) {
        recordSignedOutVoiceCleanup(account)
    }
    return purged
}

/** Settles the confirmed native wipe and its local voice drafts together, even if the caller cancels. */
internal suspend fun WhiteNoiseAppState.wipeAccountAndPurgeVoiceDrafts(account: String): WipeOutcomeFfi {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        marmotIo { signOutAndWipe(account) }.also { outcome ->
            if (outcome.localCleanup.completed) {
                // An empty startup inventory alone cannot prove removal. Persist the native result before cleanup.
                recordWipedAccountDeviceResidueCleanup(account)
                purgeCaptureDrafts(account)
            }
        }
    }
}

/** Binds local removal proof to the voice capture that existed before the native mutation or absence read. */
internal suspend fun WhiteNoiseAppState.localDeleteCaptureGuard(
    account: String,
    groupIdHex: String,
): () -> Boolean =
    withContext(Dispatchers.Main.immediate) {
        val epoch = runtimeGeneration
        val sameCapture = voiceNotes.captureTargetIsCurrent(VoiceNoteKey(account, groupIdHex))
        return@withContext { epoch == runtimeGeneration && sameCapture() }
    }

/**
 * Stops both capture owners at once and retires the removed chat's voice directory in the background, for callers that
 * cannot wait. Capture, the in-memory draft and the recovery fence change before this returns; only file work waits.
 */
internal fun WhiteNoiseAppState.releaseCaptureTarget(
    account: String,
    groupIdHex: String,
) {
    mutationsScope.launch(start = CoroutineStart.UNDISPATCHED) { retireCaptureTarget(account, groupIdHex) }
}

/**
 * Forgets the removed chat's outgoing drafts, stops both capture owners and durably retires its voice directory after
 * native confirmation, with every journal write, rename and delete on the IO dispatcher. Must start on the main
 * thread, so the in-memory release and the recovery fence land before the first suspension. Once started it finishes
 * even if the caller is cancelled, so no fence or purge is left half applied.
 */
internal suspend fun WhiteNoiseAppState.retireCaptureTarget(
    account: String,
    groupIdHex: String,
): Boolean =
    withContext(NonCancellable) {
        val key = VoiceNoteKey(account, groupIdHex)
        outgoingDrafts.forgetConversation(account, groupIdHex)
        conversationDictation.onTargetRemoved(account, groupIdHex)
        var staged: VoiceDraftEvictionCleanup.Request? = null
        var journaled = false
        val purged =
            voiceNotes.onTargetRemoved(account, groupIdHex) { deleteDraft ->
                val request = voiceDraftEvictions.stageRequest(key, confirmed = true)
                staged = request
                journaled = request.persisted
                voiceDraftEvictions.purgeActive(key, request, deleteDraft)
            }
        val retired =
            if (purged) {
                voiceDraftEvictions.complete(key, staged)
                true
            } else {
                voiceDraftEvictions.isolate(key, staged)
            }
        if (!purged || voiceDraftEvictions.contains(key)) voiceDraftEvictions.resume()
        retired || journaled
    }

/** Maps recorder failures to localized, privacy-safe user presentation. */
internal fun WhiteNoiseAppState.presentVoiceRecordingFailure(throwable: Throwable) {
    when {
        throwable is VoiceRecordingSaveException ->
            present(R.string.voice_recording_save_failed)
        throwable is IllegalStateException && throwable.message == "voice recording too short" ->
            present(R.string.voice_message_too_short)
        throwable.message?.contains("audio is in use", ignoreCase = true) == true ->
            presentFailure(
                R.string.voice_message_recording_failed,
                "VOICE_RECORDING_START",
                throwable,
                AppText.Resource(R.string.voice_message_microphone_busy),
            )
        else ->
            presentFailure(
                R.string.voice_message_recording_failed,
                "VOICE_RECORDING",
                throwable,
            )
    }
}
