package dev.ipf.whitenoise.android.audio

import java.io.File

/** Callbacks a chat's recorder reports to its process-level owner. */
internal class VoiceRecorderHooks(
    val outputDirectory: File,
    val onPermissionRequest: () -> Boolean,
    val onRecordingStarted: () -> Unit,
    val onRecordingComplete: (File, Long) -> Unit,
    val onReleasedRecordingComplete: (File, Long) -> Unit,
    val onError: (Throwable) -> Unit,
    val onAutomaticStop: (VoiceRecordingStopReason) -> Unit,
)

/** What a chat's voice note is doing, for surfaces outside the chat. */
internal enum class VoiceNoteActivity { None, Recording, Paused, Draft }
