package dev.ipf.whitenoise.android.diagnostics

import android.os.SystemClock

private const val ROUTINE_SPAN_THRESHOLD_MS = 5L
private const val NOTIFICATION_CANDIDATE_GATE_THRESHOLD_MS = 100L

/**
 * Closed phase vocabulary. No phase can be supplied by a caller as a String,
 * and routine spans below the phase threshold are silently ignored.
 */
internal enum class PerformancePhase(
    val wireName: String,
    val minimumDurationMs: Long = 0L,
) {
    PUSH_RECEIVED_HIGH("push_received_high"),
    PUSH_RECEIVED_NORMAL("push_received_normal"),
    PUSH_RECEIVED_UNKNOWN("push_received_unknown"),
    PUSH_ORIGINAL_HIGH("push_original_high"),
    PUSH_ORIGINAL_NORMAL("push_original_normal"),
    PUSH_ORIGINAL_UNKNOWN("push_original_unknown"),
    PUSH_DELETED("push_deleted"),
    PUSH_OWNER_ACCEPTED("push_owner_accepted"),
    PUSH_SERVICE_ACCEPTED("push_service_accepted"),
    PUSH_SERVICE_STARTED("push_service_started"),
    PUSH_SCHEDULED("push_scheduled"),
    PUSH_SCHEDULE_FAILED("push_schedule_failed"),
    PUSH_PERSISTENCE_FAILED("push_persistence_failed"),
    PUSH_WORKER_STARTED("push_worker_started"),
    PUSH_ATTEMPT_STARTED("push_attempt_started"),
    PUSH_ATTEMPT_FAILED("push_attempt_failed"),
    PUSH_ATTEMPT_SUCCEEDED("push_attempt_succeeded"),
    PUSH_CANDIDATE("push_candidate"),
    PUSH_POSTED("push_posted"),
    PUSH_SUPPRESSED("push_suppressed"),
    PUSH_INCOMPLETE("push_incomplete"),
    NOTIFICATION_PLATFORM_SETUP("notification_platform_setup", ROUTINE_SPAN_THRESHOLD_MS),
    ACCOUNT_REFRESH("account_refresh", ROUTINE_SPAN_THRESHOLD_MS),
    DRAFT_RECONCILIATION("draft_reconciliation", ROUTINE_SPAN_THRESHOLD_MS),
    EXTERNAL_SIGNER_REGISTRATION("external_signer_registration", ROUTINE_SPAN_THRESHOLD_MS),
    ACCOUNT_ACTIVATION("account_activation", ROUTINE_SPAN_THRESHOLD_MS),
    NOTIFICATION_PRIVACY_SETUP("notification_privacy_setup", ROUTINE_SPAN_THRESHOLD_MS),
    CLIENT_CONSTRUCTION("client_construction", ROUTINE_SPAN_THRESHOLD_MS),
    PRIVACY_RUNTIME_CONFIGURATION("privacy_runtime_configuration", ROUTINE_SPAN_THRESHOLD_MS),
    FAILED_RUNTIME_CLOSE("failed_runtime_close", ROUTINE_SPAN_THRESHOLD_MS),
    MARMOT_START("marmot_start", ROUTINE_SPAN_THRESHOLD_MS),
    CACHED_CHAT_ROWS_READY("cached_chat_rows_ready"),
    STARTUP_AVATARS_RENDERABLE("startup_avatars_renderable"),
    STARTUP_AVATARS_DECODED("startup_avatars_decoded"),
    MEMBER_DERIVED_LOCAL_READY("member_derived_local_ready"),
    FIRST_LOCAL_FRAME("first_local_frame"),
    ACCOUNT_SWITCH_MEMBER_DERIVED_DEFERRED("account_switch_member_derived_deferred"),
    ACCOUNT_SWITCH_TOP_BAR_PROFILES_READY("account_switch_top_bar_profiles_ready"),
    ACCOUNT_SWITCH_PERSISTED_PROFILES_READY("account_switch_persisted_profiles_ready"),
    ACCOUNT_SWITCH_SHORTCUTS_HIDDEN("account_switch_shortcuts_hidden"),
    ACCOUNT_SWITCH_PUBLISHED("account_switch_published"),
    ACCOUNT_SWITCH_BIND_START("account_switch_bind_start"),
    ACCOUNT_SWITCH_SEED_BOUND("account_switch_seed_bound"),
    UNREAD_AGGREGATE_REFRESH("unread_aggregate_refresh", ROUTINE_SPAN_THRESHOLD_MS),
    UNREAD_AGGREGATE_READY("unread_aggregate_ready"),
    UNREAD_SNAPSHOT_READ("unread_snapshot_read", ROUTINE_SPAN_THRESHOLD_MS),
    UNREAD_ROSTER_READY("unread_roster_ready", ROUTINE_SPAN_THRESHOLD_MS),
    UNREAD_FILTER_FIRST_RESULT_FRAME("unread_filter_first_result_frame"),
    SYSTEM_SPLASH_HANDOFF("system_splash_handoff"),
    RELAY_CATCH_UP_READY("relay_catch_up_ready"),
    NETWORK_RESTORED("network_restored"),
    RECOVERY_ATTEMPT("recovery_attempt"),
    RECOVERY_RETRY_EXHAUSTED("recovery_retry_exhausted"),
    CONNECTIVITY_WAKE_READY("connectivity_wake_ready"),
    NOTIFICATION_RECEIVER_READY("notification_receiver_ready"),
    NOTIFICATION_RECEIVER_RETRY("notification_receiver_retry"),
    NOTIFICATION_CANDIDATE_GATE("notification_candidate_gate", NOTIFICATION_CANDIDATE_GATE_THRESHOLD_MS),
    ACCOUNT_CATCH_UP_START("account_catch_up_start"),
    ACCOUNT_SUBSCRIPTION_ACTIVATED("account_subscription_activated"),
    CURRENT_REPLAY_COMPLETE("current_replay_complete"),
    DURABLE_INGEST_READY("durable_ingest_ready"),
    ACCOUNT_CATCH_UP_RETURNED("account_catch_up_returned"),
    ACCOUNT_CATCH_UP_RETRY("account_catch_up_retry"),
    CHAT_LIST_SUBSCRIPTION_RECEIVED("chat_list_subscription_received"),
    TIMELINE_SUBSCRIPTION_RECEIVED("timeline_subscription_received"),
    CHAT_LIST_PROJECTION_PUBLISHED("chat_list_projection_published"),
    CONNECTION_SESSION_ATTEMPT("connection_session_attempt"),
    CONNECTION_SESSION_VALIDATION("connection_session_validation"),
    CONNECTION_SESSION_ENDED("connection_session_ended"),
    CONNECTION_FOREGROUND("connection_foreground"),
    CONNECTION_RELAY_SAMPLE("connection_relay_sample"),
    CONNECTION_NETWORK_RECOVERY("connection_network_recovery"),
    CONNECTION_NETWORK_LOST("connection_network_lost"),
    CONNECTION_CATCH_UP_SUCCEEDED("connection_catch_up_succeeded"),
    CONNECTION_CATCH_UP_FAILED("connection_catch_up_failed"),
    CONNECTION_CATCH_UP_SUPERSEDED("connection_catch_up_superseded"),
    CONNECTION_READY("connection_ready"),
    CONNECTION_INVALIDATED("connection_invalidated"),
    CONNECTION_MODE_FCM("connection_mode_fcm"),
    CONNECTION_MODE_LOCAL("connection_mode_local"),
    CONNECTION_KEEP_CONNECTED_ON("connection_keep_connected_on"),
    CONNECTION_KEEP_CONNECTED_OFF("connection_keep_connected_off"),
    CONNECTION_CHAT_LIST_OPEN("connection_chat_list_open"),
    CONNECTION_CHATS_OPEN("connection_chats_open"),
    CONNECTION_CHAT_LIST_COMPLETED("connection_chat_list_completed"),
    CONNECTION_CHATS_COMPLETED("connection_chats_completed"),
    CONNECTION_SUBSCRIPTION_FAILED("connection_subscription_failed"),
    CONNECTION_SUBSCRIPTION_CANCELLED("connection_subscription_cancelled"),
    CONNECTION_SOURCE_CHANGED("connection_source_changed"),
    CONNECTION_RETRY_WAIT("connection_retry_wait"),
    CONNECTION_RETRY_REQUESTED("connection_retry_requested"),
    CONNECTION_PHASE_IDLE("connection_phase_idle"),
    CONNECTION_PHASE_VALIDATING("connection_phase_validating"),
    CONNECTION_PHASE_ATTEMPTING("connection_phase_attempting"),
    CONNECTION_PHASE_READY("connection_phase_ready"),
    CONNECTION_BANNER_HIDDEN("connection_banner_hidden"),
    CONNECTION_BANNER_OFFLINE("connection_banner_offline"),
    CONNECTION_BANNER_CONNECTING("connection_banner_connecting"),
    CONNECTION_BANNER_CATCHING_UP("connection_banner_catching_up"),
    CONNECTION_BANNER_CONNECTED("connection_banner_connected"),
    TIMELINE_PROJECTION_PUBLISHED("timeline_projection_published"),
    RECOVERY_FIRST_VISIBLE_FRAME("recovery_first_visible_frame"),
    ACCEPTED("accepted"),
    CHAT_LIST_PREVIEW_DROPPED("chat_list_preview_dropped"),
    OPTIMISTIC_SHOWN("optimistic_shown"),
    COMMIT_LOCK_ACQUIRED("commit_lock_acquired", ROUTINE_SPAN_THRESHOLD_MS),
    FFI_START("ffi_start"),
    FFI_RETURN("ffi_return", ROUTINE_SPAN_THRESHOLD_MS),
    TRANSPORT_COMPLETE("transport_complete"),
    FFI_ERROR("ffi_error"),
    TRANSIENT_RETRY("transient_retry"),
    DURABLE_ACCEPTED("durable_accepted"),
    ENGINE_PHASE_UNAVAILABLE("engine_phase_unavailable"),
    CONVERGENCE_START("convergence_start"),
    CONVERGENCE_RETURN("convergence_return"),
    CONVERGENCE_DEFERRED("convergence_deferred"),
    PENDING_CHECKPOINT_10S("pending_checkpoint_10s"),
    PENDING_CHECKPOINT_60S("pending_checkpoint_60s"),
    DELIVERY_UNCERTAIN("delivery_uncertain"),
    SENT_FLIP("sent_flip"),
    SEND_COMPLETE("send_complete"),
    SEND_FAILED("send_failed"),
    MANUAL_RETRY("manual_retry"),
    ECHO_RECONCILE("echo_reconcile"),
    TIMELINE_SETTLED("timeline_settled"),
    CHAT_LIST_SETTLED("chat_list_settled"),
    MEDIA_UPLOAD_START("media_upload_start"),
    MEDIA_UPLOAD_RETURN("media_upload_return"),
    MEDIA_UPLOAD_REUSED("media_upload_reused"),
    MEDIA_PUBLISH_START("media_publish_start"),
    MEDIA_PUBLISH_RETURN("media_publish_return"),
    MEDIA_PUBLISH_COMBINED("media_publish_combined"),
    ATTACHMENT_REQUESTED("attachment_requested"),
    ATTACHMENT_MEMORY_LOOKUP("attachment_memory_lookup"),
    ATTACHMENT_DISK_LOOKUP("attachment_disk_lookup"),
    ATTACHMENT_ACQUISITION_START("attachment_acquisition_start"),
    ATTACHMENT_NATIVE_SNAPSHOT("attachment_native_snapshot"),
    ATTACHMENT_NATIVE_DEMAND("attachment_native_demand"),
    ATTACHMENT_TRANSFER_UPDATE("attachment_transfer_update"),
    ATTACHMENT_PLAINTEXT_READY("attachment_plaintext_ready"),
    ATTACHMENT_FETCH_FAILED("attachment_fetch_failed"),
    EVENTS_DROPPED("events_dropped"),
    PAGE_ANCHOR("page_anchor"),
    PAGE_WINDOW("page_window"),
    PAGE_APPLY("page_apply"),
    PAGE_COMPLETE("page_complete"),
    EVENT_CARD_CACHE_WARM("event_card_cache_warm"),
    EVENT_CARD_PAGE_WARM("event_card_page_warm"),
    FORWARD_SOURCE_REFERENCE_RESOLVED("forward_source_reference_resolved"),
    FORWARD_SOURCE_LOOKUP("forward_source_lookup"),
    FORWARD_SOURCE_DOWNLOAD_START("forward_source_download_start"),
    FORWARD_SOURCE_DOWNLOAD_RETURN("forward_source_download_return"),
    FORWARD_SOURCE_READY("forward_source_ready"),
    FORWARD_COMPLETE("forward_complete"),
    INPUT_DISPATCH("input_dispatch"),
    FIRST_FRAME("first_frame"),
    USEFUL_FRAME("useful_frame"),
    SETTLED("settled"),
    BLANK_FRAMES("blank_frames"),
    JANK_SUMMARY("jank_summary"),
    LOADING_VISIBLE("loading_visible"),
}

private const val MAX_MEMBERSHIP_PROJECTION_TRACES = 32

/** Controller-local, bounded timings. Row/request keys are used in memory and never sent to the emitter. */
internal class GroupMembershipTimings(
    private val begin: (PerformanceOperation) -> PerformanceTrace? = { PerformanceDiagnostics.begin(it) },
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val record: (PerformanceTrace, PerformancePhase, Long) -> Unit = { trace, phase, elapsed ->
        PerformanceDiagnostics.record(trace, phase, elapsedMs = elapsed)
    },
) {
    private var pendingId: String? = null
    private var pendingTrace: PerformanceTrace? = null
    private var pendingFrameRecorded = false
    private val projections = linkedMapOf<String, PerformanceTrace>()

    fun pendingAccepted(id: String) {
        pendingId = id
        pendingFrameRecorded = false
        pendingTrace = begin(PerformanceOperation.GROUP_MEMBERSHIP_PENDING)
        pendingTrace?.let { record(it, PerformancePhase.ACCEPTED, 0L) }
    }

    fun pendingFrame(id: String) {
        if (pendingId != id || pendingFrameRecorded) return
        pendingFrameRecorded = true
        pendingTrace?.let { recordFrame(it) }
    }

    fun pendingSettled(id: String) {
        if (pendingId != id) return
        pendingId = null
        pendingTrace = null
    }

    fun projectionArrived(id: String) {
        if (id in projections) return
        val trace = begin(PerformanceOperation.GROUP_MEMBERSHIP_PROJECTION) ?: return
        if (projections.size == MAX_MEMBERSHIP_PROJECTION_TRACES) projections.remove(projections.keys.first())
        projections[id] = trace
        record(trace, PerformancePhase.TIMELINE_SUBSCRIPTION_RECEIVED, 0L)
    }

    fun projectionFrame(id: String) {
        projections.remove(id)?.let { recordFrame(it) }
    }

    private fun recordFrame(trace: PerformanceTrace) {
        record(trace, PerformancePhase.FIRST_LOCAL_FRAME, (nowMs() - trace.startedAtMs).coerceAtLeast(0L))
    }
}
