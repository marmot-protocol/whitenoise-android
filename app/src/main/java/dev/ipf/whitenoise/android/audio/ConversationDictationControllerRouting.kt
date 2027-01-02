@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.CALLER_AUDIO_PROBE_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.FOREGROUND_READINESS_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROVIDER_READINESS_TIMEOUT_MILLIS

/**
 * Resolves the dictation provider and continues into disclosure or capture routing.
 *
 * Synchronous platforms complete inline without entering [ConversationDictationState.CheckingProvider];
 * asynchronous platforms enter the bounded readiness phase while discovery runs off Main.
 */
internal fun ConversationDictationController.prepareAndStartTarget(
    sessionId: Long,
    target: ConversationDictationTarget,
    disclosureAccepted: (DictationDisclosureIdentity?) -> Boolean,
) {
    var settled = false
    var asyncPending = false

    /** Completes provider preparation once and routes to disclosure or capture. */
    fun complete(prepared: Boolean) {
        val checking = state as? ConversationDictationState.CheckingProvider
        val stillCurrent = !asyncPending || checking?.sessionId == sessionId
        if (settled || !stillCurrent) return
        settled = true
        if (asyncPending) {
            if (abortUnavailableFreshReplyRetry(sessionId, target)) return
            recognitionDeadlines.clearSession()
            readinessHandle?.cancel()
            readinessHandle = null
        }
        routePreparedProvider(sessionId, target, prepared, disclosureAccepted)
    }

    val handle =
        runCatching {
            platform.prepareProviderSelectionAsync(::complete)
        }.getOrElse { failure ->
            if (failure !is RuntimeException || settled) throw failure
            complete(false)
            ConversationDictationTimeoutHandle {}
        }
    if (!settled) {
        asyncPending = true
        armProviderSelectionTimeout(sessionId, target, handle) {
            if (!settled) {
                settled = true
                true
            } else {
                false
            }
        }
    } else {
        handle.cancel()
    }
}

/** Routes one completed provider lookup into selection, disclosure, or capture. */
private fun ConversationDictationController.routePreparedProvider(
    sessionId: Long,
    target: ConversationDictationTarget,
    prepared: Boolean,
    disclosureAccepted: (DictationDisclosureIdentity?) -> Boolean,
) {
    if (!prepared) {
        state = ConversationDictationState.ProviderSelectionRequired(sessionId, target)
        return
    }
    val pendingDisclosure = pendingDisclosureForCurrentProvider(sessionId, target, disclosureAccepted)
    if (pendingDisclosure != null) {
        state = pendingDisclosure
    } else {
        startTarget(sessionId, target)
    }
}

/** Enters CheckingProvider and fails with TimedOut if off-main provider discovery does not settle in time. */
private fun ConversationDictationController.armProviderSelectionTimeout(
    sessionId: Long,
    target: ConversationDictationTarget,
    handle: ConversationDictationTimeoutHandle,
    claimTimeout: () -> Boolean,
) {
    beginProviderCheck(sessionId, target)
    armSessionTimeout(sessionId, PROVIDER_READINESS_TIMEOUT_MILLIS, "provider_selection") {
        val checking = state as? ConversationDictationState.CheckingProvider
        if (checking?.sessionId == sessionId && claimTimeout()) {
            if (abortUnavailableFreshReplyRetry(sessionId, target)) return@armSessionTimeout
            emitReadiness(ConversationDictationReadinessPhase.TimedOut)
            fail(sessionId, target, ConversationDictationFailure.TimedOut)
        }
    }
    readinessHandle = handle
}

/** Routes a captured target to either app-owned recognition or provider compatibility UI. */
internal fun ConversationDictationController.startTarget(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    conversationDictationDiagnostic("event=start_target mode=${target.mode.name}")
    when (target.mode) {
        ConversationDictationMode.InApp -> startInAppOrDivertToProvider(sessionId, target)
        ConversationDictationMode.ProviderActivity -> prepareProviderActivity(sessionId, target)
    }
}

/**
 * Chooses the one surface this gesture will show.
 *
 * An unprivileged provider can only serve an app-owned session when it transcribes
 * the audio White Noise captures. Deciding that here, from what is already known about the
 * installed provider build, keeps one gesture to one UI: the in-app controls never hand an
 * already-rejected session to the provider's own recognition Activity mid-gesture.
 */
internal fun ConversationDictationController.startInAppOrDivertToProvider(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    // A platform that cannot answer is treated as one that never needed caller audio, which is
    // the path every configuration used before this routing existed.
    val requirement =
        runCatching(platform::callerAudioRequirement)
            .getOrDefault(ConversationDictationCallerAudioRequirement.NotNeeded)
    conversationDictationDiagnostic("event=caller_audio_requirement requirement=${requirement.name}")
    if (requirement == ConversationDictationCallerAudioRequirement.Unknown) {
        probeCallerAudioSupport(sessionId, target)
    } else {
        routeByCallerAudioRequirement(sessionId, target, requirement)
    }
}

/** Sends this session to app-owned capture, or to the only surface that can still capture. */
internal fun ConversationDictationController.routeByCallerAudioRequirement(
    sessionId: Long,
    target: ConversationDictationTarget,
    requirement: ConversationDictationCallerAudioRequirement,
) {
    if (requirement.allowsInAppCapture) {
        startOrRequestPermission(sessionId, target)
        return
    }
    // The provider ignores caller-supplied audio and cannot open the microphone for an
    // app-owned session, so its own recognition UI is the only surface that can capture.
    prepareProviderActivity(
        sessionId,
        target.copy(mode = ConversationDictationMode.ProviderActivity),
    )
}

/**
 * Asks the resolved provider once, without opening the microphone, and routes this exact
 * session on the answer. [ConversationDictationState.CheckingProvider] already renders as the
 * bounded readiness phase, so the wait needs no new surface.
 */
internal fun ConversationDictationController.probeCallerAudioSupport(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val probeId = ++nextProviderQuestionId
    pendingProviderQuestionId = probeId
    beginProviderCheck(sessionId, target)
    conversationDictationDiagnostic("event=caller_audio_probe_start")
    armSessionTimeout(sessionId, CALLER_AUDIO_PROBE_TIMEOUT_MILLIS, "caller_audio_probe") {
        resolveCallerAudioProbe(probeId, sessionId, target, ConversationDictationCallerAudioRequirement.Unknown)
    }
    val handle =
        runCatching {
            platform.probeCallerAudioSupport { requirement ->
                resolveCallerAudioProbe(probeId, sessionId, target, requirement)
            }
        }.getOrElse { failure ->
            if (failure !is RuntimeException) throw failure
            // A platform that cannot even start the question has established nothing about the
            // descriptor, so this session resolves as unknown rather than failing the gesture.
            conversationDictationDiagnostic(
                "event=caller_audio_probe_start_failed type=${failure.javaClass.simpleName}",
            )
            resolveCallerAudioProbe(probeId, sessionId, target, ConversationDictationCallerAudioRequirement.Unknown)
            ConversationDictationTimeoutHandle {}
        }
    // A synchronous answer has already routed this session, and that routing can own a
    // readiness handle of its own, so only a still-pending probe adopts this one.
    if (pendingProviderQuestionId == probeId) readinessHandle = handle else handle.cancel()
}

/** Enters the provider-check state for [target] and reports the readiness phase. */
internal fun ConversationDictationController.beginProviderCheck(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val startedAt = elapsedRealtime()
    readinessStartedAtMillis = startedAt
    state = ConversationDictationState.CheckingProvider(sessionId, target, startedAt)
    emitReadiness(ConversationDictationReadinessPhase.CheckingService)
}

/**
 * Applies the first answer a probe produces and discards every later one.
 *
 * An answer that establishes nothing about caller-supplied audio keeps app-owned capture, where
 * the real failure stays visible, instead of sending the user into provider UI whose engine
 * would fail the same way.
 */
internal fun ConversationDictationController.resolveCallerAudioProbe(
    probeId: Long,
    sessionId: Long,
    target: ConversationDictationTarget,
    requirement: ConversationDictationCallerAudioRequirement,
) {
    if (pendingProviderQuestionId != probeId) return
    val checking = state as? ConversationDictationState.CheckingProvider
    if (checking?.sessionId != sessionId) return
    pendingProviderQuestionId = null
    recognitionDeadlines.clearSession()
    readinessHandle?.cancel()
    readinessHandle = null
    conversationDictationDiagnostic("event=caller_audio_probe_result requirement=${requirement.name}")
    // A divert publishes its own readiness sequence from the provider-Activity check.
    if (requirement.allowsInAppCapture) emitReadiness(ConversationDictationReadinessPhase.ServiceReady)
    routeByCallerAudioRequirement(sessionId, target, requirement)
}

/** Performs the bounded microphone-free readiness check before provider UI launch. */
internal fun ConversationDictationController.prepareProviderActivity(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    conversationDictationDiagnostic("event=provider_activity_check_start")
    beginProviderCheck(sessionId, target)
    if (abortUnavailableFreshReplyRetry(sessionId, target)) return
    armSessionTimeout(sessionId, PROVIDER_READINESS_TIMEOUT_MILLIS, "provider_readiness") {
        if (abortUnavailableFreshReplyRetry(sessionId, target)) return@armSessionTimeout
        emitReadiness(ConversationDictationReadinessPhase.TimedOut)
        fail(sessionId, target, ConversationDictationFailure.TimedOut)
    }
    val handle =
        platform.checkRecognitionActivity { available ->
            conversationDictationDiagnostic("event=provider_activity_check_result available=$available")
            val checking = state as? ConversationDictationState.CheckingProvider
            if (checking?.sessionId != sessionId) return@checkRecognitionActivity
            if (abortUnavailableFreshReplyRetry(sessionId, target)) return@checkRecognitionActivity
            recognitionDeadlines.clearSession()
            readinessHandle = null
            if (!available) {
                emitReadiness(ConversationDictationReadinessPhase.ProviderUnavailable)
                fail(sessionId, target, ConversationDictationFailure.ProviderUnavailable)
                return@checkRecognitionActivity
            }
            emitReadiness(ConversationDictationReadinessPhase.ServiceReady)
            state = ConversationDictationState.ProviderActivityRequired(sessionId, target)
            providerActivityRequestIdState.longValue += 1L
        }
    if (state is ConversationDictationState.CheckingProvider) readinessHandle = handle else handle.cancel()
}

/** Checks provider and White Noise's runtime grant before creating a recognizer generation. */
internal fun ConversationDictationController.startOrRequestPermission(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    state = ConversationDictationState.Starting(sessionId, target)
    val configured = platform.pinnedRecognitionConfigured()
    conversationDictationDiagnostic("event=recognition_configured configured=$configured")
    val microphoneAccess = platform.microphoneAccess()
    if (abortUnavailableFreshReplyRetry(sessionId, target)) return
    conversationDictationDiagnostic("event=microphone_preflight access=${microphoneAccess.name}")
    // Routing has already chosen this gesture's capture surface. A failed in-app session
    // stays here with recovery; it never opens a second recording UI mid-gesture.
    if (!configured) {
        val failure =
            when (microphoneAccess) {
                ConversationDictationMicrophoneAccess.AppOpDenied ->
                    ConversationDictationFailure.PermissionPermanentlyDenied
                ConversationDictationMicrophoneAccess.MicrophoneMuted ->
                    ConversationDictationFailure.MicrophoneMuted
                ConversationDictationMicrophoneAccess.Granted,
                ConversationDictationMicrophoneAccess.RuntimePermissionRequired,
                -> ConversationDictationFailure.ProviderUnavailable
            }
        fail(sessionId, target, failure)
        return
    }
    when (microphoneAccess) {
        ConversationDictationMicrophoneAccess.Granted -> startWhenProviderAvailable(sessionId, target)
        ConversationDictationMicrophoneAccess.RuntimePermissionRequired -> {
            state = ConversationDictationState.PermissionRequired(sessionId, target)
            permissionRequestIdState.longValue += 1L
        }
        ConversationDictationMicrophoneAccess.AppOpDenied,
        ConversationDictationMicrophoneAccess.MicrophoneMuted,
        -> requestNativeMicrophoneUnblock(sessionId, target)
    }
}

/** Re-checks the selected provider after permission is known before opening the microphone. */
internal fun ConversationDictationController.startWhenProviderAvailable(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    state = ConversationDictationState.Starting(sessionId, target)
    val available = platform.recognitionAvailable()
    if (abortUnavailableFreshReplyRetry(sessionId, target)) return
    conversationDictationDiagnostic("event=recognition_available available=$available")
    if (available) {
        startWhenModelReady(sessionId, target)
    } else {
        fail(sessionId, target, ConversationDictationFailure.ProviderUnavailable)
    }
}

/** Publishes pending ownership before enqueueing, without treating enqueue success as promotion. */
internal fun ConversationDictationController.ensureDurableSession(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    if (!foregroundLease.begin()) return foregroundLease.ready
    val token = requireNotNull(notificationSessionToken)
    foregroundLease.armPromotionTimeout(
        scheduleTimeout(FOREGROUND_READINESS_TIMEOUT_MILLIS) {
            if (foregroundLease.active && !foregroundLease.ready && notificationSessionToken == token) {
                failDurableSessionStart(sessionId, target, ConversationDictationFailure.TimedOut)
            }
        },
    )
    val started = runCatching { startDurableSession(token) { onDurableServiceReady(token) } }.getOrDefault(false)
    conversationDictationDiagnostic("event=foreground_service_start requested=$started")
    if (foregroundLease.active && notificationSessionToken == token) {
        if (started) {
            if (foregroundLease.acceptStart()) onDurableServiceReady(token)
        } else {
            failDurableSessionStart(sessionId, target, ConversationDictationFailure.Unknown)
        }
    }
    // The acknowledgement path owns continuation, including a synchronous test/platform callback.
    return false
}

/** A service that does not start cannot discard a recording that is already there, sealed or still going on. */
internal fun ConversationDictationController.failDurableSessionStart(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationFailure,
) {
    releaseDurableSessionLease()
    // A foreground recovery reattach must not replace or erase the retained failure, and a send that came back to
    // the slot goes on without the service.
    if (leaseOnlyProtects) return
    if (runCatching(platform::callerAudioHasPending).getOrDefault(false)) {
        failWithRetainedCallerAudio(sessionId, target, failure)
    } else {
        fail(sessionId, target, failure)
    }
}

/** Claims the ready provider Activity and releases the startup failure before launch. */
internal fun ConversationDictationController.claimProviderActivityLaunch(requestId: Long): Boolean {
    if (requestId != providerActivityRequestId) {
        conversationDictationDiagnostic("event=provider_activity_launch_claimed claimed=false reason=stale_request")
        return false
    }
    val pending = state as? ConversationDictationState.ProviderActivityRequired
    if (pending == null) {
        conversationDictationDiagnostic("event=provider_activity_launch_claimed claimed=false reason=state")
        return false
    }
    if (abortUnavailableFreshReplyRetry(pending.sessionId, pending.target)) return false
    restart.freshReplyRetryFailure = null
    emitReadiness(ConversationDictationReadinessPhase.LaunchingProvider)
    state = ConversationDictationState.ProviderActivityActive(pending.sessionId, pending.target)
    conversationDictationDiagnostic("event=provider_activity_launch_claimed claimed=true")
    return true
}
