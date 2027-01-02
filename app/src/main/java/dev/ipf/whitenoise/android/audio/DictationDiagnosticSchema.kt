package dev.ipf.whitenoise.android.audio

private const val MAX_DIAGNOSTIC_EVENT_CHARS = 2048

/** A closed export schema. Never persist a raw diagnostic string, exception or provider identity. */
internal object DictationDiagnosticSchema {
    private val events =
        setOf(
            "account_unavailable",
            "app_locked_after_finish",
            "app_record_audio_access",
            "app_record_audio_permission",
            "app_visibility",
            "audio_focus_lost_after_finish",
            "callback_beginning_of_speech",
            "callback_end_of_speech",
            "callback_error",
            "callback_ready",
            "callback_rejected",
            "callback_result",
            "caller_audio_backpressure",
            "caller_audio_chunk_fed",
            "caller_audio_chunk_sealed",
            "caller_audio_closed",
            "caller_audio_feed_ended",
            "caller_audio_feed_failed",
            "caller_audio_finish",
            "caller_audio_idle_recycled",
            "caller_audio_known",
            "caller_audio_mode",
            "caller_audio_open_failed",
            "caller_audio_pipe_failed",
            "caller_audio_probe_error",
            "caller_audio_probe_result",
            "caller_audio_probe_session",
            "caller_audio_probe_settled",
            "caller_audio_probe_setup_failed",
            "caller_audio_probe_start",
            "caller_audio_probe_start_failed",
            "caller_audio_progress",
            "caller_audio_requirement",
            "caller_audio_retry_exhausted",
            "caller_audio_retry_requested",
            "caller_audio_retry_scheduled",
            "caller_audio_retry_skipped",
            "caller_audio_seal_failed",
            "caller_audio_silence_acknowledged",
            "caller_audio_speech_detected",
            "caller_audio_start_failed",
            "caller_audio_started",
            "caller_audio_tail_dropped",
            "caller_audio_unavailable",
            "caller_audio_write_stalled",
            "completion_action",
            "create_recognizer",
            "failure_reason",
            "failure_recovery",
            "finish_timing",
            "follow_up",
            "foreground_notification_closed",
            "foreground_service_destroyed",
            "foreground_service_enqueue_failed",
            "foreground_service_handed_over",
            "foreground_service_on_start",
            "foreground_service_promoted",
            "foreground_service_promotion_rejected",
            "foreground_service_start",
            "foreground_service_stop",
            "foreground_service_stop_requested",
            "microphone_lease",
            "microphone_lease_released",
            "microphone_preflight",
            "model_readiness",
            "origin_visibility",
            "paste_write",
            "platform_cancel",
            "platform_destroy",
            "platform_error",
            "platform_event",
            "platform_language_detection",
            "platform_partial_results",
            "platform_segment_results",
            "platform_segmented_session_end",
            "platform_start_listening",
            "platform_stop_listening",
            "provider_activity_cancelled",
            "provider_activity_check_result",
            "provider_activity_check_start",
            "provider_activity_launch_claimed",
            "provider_activity_launch_failed",
            "provider_activity_result",
            "recognition_available",
            "recognition_configured",
            "recognizer_generation_start",
            "recognizer_restart_scheduled",
            "recognizer_start_exception",
            "recognizer_start_timeout",
            "recovery_owner_release",
            "request_start",
            "retry",
            "send_outcome",
            "service_ownership",
            "session_abort",
            "session_failed",
            "session_finished",
            "session_started",
            "silence_check_armed",
            "silence_check_complete",
            "silence_check_rearmed",
            "start_target",
            "state_changed",
            "target_removed",
            "target_validation",
            "task_removed",
            "thin_result",
            "watchdog_armed",
            "watchdog_cancelled",
            "watchdog_fired",
        )
    private val numbers =
        setOf(
            "session",
            "active_session",
            "uptime_ms",
            "callback_session",
            "generation",
            "chunk",
            "code",
            "elapsed_ms",
            "delay_ms",
            "bytes",
            "replay_bytes",
            "new_bytes",
            "replay_parts",
            "request_seconds",
            "buffered",
            "ms",
            "first_sample",
            "last_sample",
            "timeout_ms",
            "restart",
            "sample_rate",
            "channels",
            "attempts",
            "retry",
            "silence_ms",
            "buffer_seconds",
            "version_code",
            "read",
            "tap_to_capture_closed_ms",
            "tap_to_last_result_ms",
            "tap_to_delivered_ms",
            "tap_to_transcript_ready_ms",
            "generations_after_tap",
            "retries_after_tap",
            "settle_wait_ms",
            "audio_ms",
            "follow_up_session",
            "for_session",
            "returned_session",
            "aside_session",
            "queued",
            "count",
        )
    private val booleans =
        setOf(
            "accepted",
            "durable",
            "visible",
            "foreground",
            "has_text",
            "retained_audio",
            "retained_transcript",
            "finish_requested",
            "heard_speech",
            "enabled",
            "configured",
            "available",
            "system_selected",
            "provider_records",
            "supported",
            "ready",
            "claimed",
            "speech",
            "pending",
            "caller_audio",
            "continuous",
            "context_edges",
            "active",
            "has_controller",
            "initialized",
            "requested",
            "granted",
            "speech_seen",
            "same_provider",
            "acquired",
            "reserved",
            "started",
            "ended",
            "same_conversation",
        )
    private val categories =
        setOf(
            "requirement",
            "access",
            "type",
            "mode",
            "failure",
            "reason",
            "outcome",
            "phase",
            "from",
            "to",
            "result",
            "action",
            "path",
            "source",
            "fallback",
            "encoding",
            "chunk_seconds",
            "state",
            "chosen",
        )
    private val allowedCategoryValues =
        setOf(
            "automatic",
            "explicit",
            "SendBlocked",
            "Interrupted",
            "audio_focus_lost",
            "app_locked",
            "PasteIntoDraft",
            "SendOnFinish",
            "Done",
            "Idle",
            "ProviderSelectionRequired",
            "DisclosureRequired",
            "PermissionRequired",
            "CheckingProvider",
            "Starting",
            "Listening",
            "Processing",
            "ProviderActivityRequired",
            "ProviderActivityActive",
            "Failed",
            "Cancel",
            "Paste",
            "Send",
            "none",
            "continued",
            "waiting_for_membership",
            "aborted",
            "stale",
            "completed",
            "cancelled",
            "replaced",
            "retained",
            "parked",
            "protected",
            "failed",
            "accepted",
            "retry",
            "append",
            "fallback",
            "pending_visible",
            "durably_accepted",
            "terminal_failure",
            "rejected_before_transport",
            "handed_over",
            "recalled",
            "send_prepared",
            "app_background",
            "task_removed",
            "service_destroyed",
            "account_unavailable",
            "processing",
            "caller_audio_drain",
            "caller_audio_idle",
            "session",
            "recognizer_start",
            "provider_readiness",
            "caller_audio_probe",
            "model_readiness",
            "capture",
            "delivery",
            "provider_result",
            "start",
            "stop",
            "teardown",
            "silence",
            "speech",
            "no_speech",
            "target_unavailable",
            "provider_activity_active",
            "transcript_pending",
            "session_active",
            "reply_unavailable",
            "state",
            "delivery_in_progress",
            "not_failed",
            "delivery_unknown",
            "fresh_start",
            "latest_draft",
            "failure",
            "draft_conflict",
            "dispatch_unavailable",
            "edited_translation",
            "write_rejected",
            "write_retries_exhausted",
            "interrupted",
            "timeout_or_interrupted",
            "timeout",
            "rejected",
            "buffer_full",
            "silenced",
            "stopped",
            "stop_capture",
            "skip_quiet",
            "read_failed",
            "requeue",
            "IOException",
            "ErrnoException",
            "SecurityException",
            "IllegalStateException",
            "RuntimeException",
            "OutOfMemoryError",
            "ConversationDictationAudioFocusDenied",
            "ConversationDictationCaptureUnavailableException",
            "ConversationDictationProviderUnavailableException",
            "ForegroundServiceStartNotAllowedException",
            "ForegroundServiceDidNotStartInTimeException",
            "DeadObjectException",
            "RemoteException",
            "IllegalArgumentException",
            "other",
            "not_dispatched",
            "stale_request",
            "stale_controls",
            "discarded",
            "requested",
            "sealed",
            "stepped_aside",
            "returned",
            "aside_ended",
            "promotion",
            "edit_ended",
            "recovery_expired",
            "target_removed",
            "follow_up_previous_undelivered",
            "transcript_retained",
            "session_cancelled",
            "connection_restored",
            "removed",
            "result",
            "permission",
            "provider_disconnected",
            "recording",
            "no_speech_advanced",
            "short_settle_disconnect",
            "retained_transcript",
            "already_finishing",
            "retain",
            "advance",
            "accept",
            "hear_again",
            "second_hearing",
            "draft_only",
            "local",
            "provider_microphone",
            "pcm16",
            "paste",
            "send",
            "10-30",
            "10-15",
            "45-60",
        ) + ConversationDictationFailure.entries.map { it.name } +
            ConversationDictationMode.entries.map { it.name } +
            ConversationDictationDeliveryMode.entries.map { it.name } +
            ConversationDictationTargetValidation.entries.flatMap { listOf(it.name, "target_${it.name}") } +
            ConversationDictationMicrophoneAccess.entries.map { it.name } +
            ConversationDictationCallerAudioRequirement.entries.map { it.name } +
            ConversationDictationReadinessPhase.entries.map { it.name } +
            OfflineSpeechModelReadiness.entries.map { it.name } +
            OfflineSpeechFailureReason.entries.map { it.name }

    /** Unknown fields and free-form values are counted and dropped, never copied into the export. */
    fun fields(event: String): Map<String, Any>? = parse(event)?.fields

    fun parse(event: String): DictationDiagnosticEvent? {
        val tokens =
            event
                .takeIf { it.length <= MAX_DIAGNOSTIC_EVENT_CHARS }
                .orEmpty()
                .split(' ')
                .mapNotNull { token ->
                    val separator = token.indexOf('=')
                    if (separator <= 0) null else token.substring(0, separator) to token.substring(separator + 1)
                }.toMap()
        val name = tokens["event"]?.takeIf { it in events } ?: return null
        var filtered = 0L
        val fields =
            buildMap<String, Any> {
                put("event", name)
                tokens.filterKeys { it != "event" }.forEach { (key, value) ->
                    retainField(key, value)
                    if (!containsKey(key)) filtered += 1
                }
            }
        return DictationDiagnosticEvent(fields, filtered)
    }

    private fun MutableMap<String, Any>.retainField(
        key: String,
        value: String,
    ) {
        if (key == "reason" && value.startsWith("read=")) {
            value.removePrefix("read=").toIntOrNull()?.let {
                put("reason", "read_failed")
                put("read_code", it)
            }
        } else {
            retainedValue(key, value)?.let { put(key, it) }
        }
    }

    private fun retainedValue(
        key: String,
        value: String,
    ): Any? =
        when {
            key in numbers -> value.toLongOrNull()
            key == "state" -> value.toLongOrNull() ?: value.takeIf { it == "none" }
            key in setOf("type", "error") -> value.takeIf { it in allowedCategoryValues } ?: "other"
            key == "peak" -> validPeak(value)
            key in booleans -> value.toBooleanStrictOrNull()
            key in categories -> value.takeIf { it in allowedCategoryValues }
            else -> null
        }

    private fun validPeak(value: String): Double? = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 }
}

internal data class DictationDiagnosticEvent(
    val fields: Map<String, Any>,
    val filteredFields: Long,
)

/** These closed labels describe UI lifecycle state without serializing its private target or text. */
internal fun ConversationDictationState.diagnosticPhase(): String =
    when (this) {
        ConversationDictationState.Idle -> "Idle"
        is ConversationDictationState.ProviderSelectionRequired -> "ProviderSelectionRequired"
        is ConversationDictationState.DisclosureRequired -> "DisclosureRequired"
        is ConversationDictationState.PermissionRequired -> "PermissionRequired"
        is ConversationDictationState.CheckingProvider -> "CheckingProvider"
        is ConversationDictationState.Starting -> "Starting"
        is ConversationDictationState.Listening -> "Listening"
        is ConversationDictationState.Processing -> "Processing"
        is ConversationDictationState.ProviderActivityRequired -> "ProviderActivityRequired"
        is ConversationDictationState.ProviderActivityActive -> "ProviderActivityActive"
        is ConversationDictationState.Failed -> "Failed"
    }

/** Observes visibility without storing the private conversation identity in the diagnostic trace. */
internal class DictationDiagnosticLifecycle {
    private var originVisible: Boolean? = null

    /** Logs a change in whether the dictation target is visible, and forgets the last value outside a session. */
    fun originVisibility(
        controller: () -> ConversationDictationController,
        visible: (ConversationDictationTarget) -> Boolean,
    ) {
        if (DictationDiagnostics.activeSession == 0L) {
            originVisible = null
            return
        }
        val active = controller()
        val target = active.state.target ?: return
        val next = visible(target)
        if (next != originVisible) {
            originVisible = next
            conversationDictationDiagnostic(
                "event=origin_visibility visible=$next session=${active.state.sessionId}",
            )
        }
    }

    /** Logs the app returning to the foreground during a diagnostic session. */
    fun foreground(controller: () -> ConversationDictationController) {
        if (DictationDiagnostics.activeSession != 0L) {
            conversationDictationDiagnostic(
                "event=app_visibility foreground=true durable=${controller().hasDurableSession}",
            )
        }
    }
}
