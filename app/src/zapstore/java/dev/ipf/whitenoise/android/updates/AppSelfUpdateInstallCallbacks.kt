package dev.ipf.whitenoise.android.updates

import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Retains background installer confirmation intents and relays post-confirmation install failures. */
internal object AppSelfUpdateInstallCallbacks {
    private const val INVALID_SESSION_ID = -1

    private data class PendingConfirmation(
        val sessionId: Int,
        val launchIntent: Intent,
    )

    private val pendingConfirmation = AtomicReference<PendingConfirmation?>(null)
    private val foregroundContext = AtomicReference<Context?>(null)
    private val foregroundListenerRegistered = AtomicBoolean(false)
    private val failureListener = AtomicReference<(() -> Unit)?>(null)

    /** Returns the session ID currently awaiting foreground confirmation, or -1 if none. */
    fun pendingSessionId(): Int = pendingConfirmation.get()?.sessionId ?: INVALID_SESSION_ID

    /** Returns whether an installer confirmation intent is retained for foreground resumption. */
    fun hasPendingConfirmation(): Boolean = pendingConfirmation.get() != null

    /** Retains [launchIntent] for foreground resume and posts a tap-to-continue notification. */
    fun retainPendingConfirmation(
        context: Context,
        sessionId: Int,
        launchIntent: Intent,
    ) {
        val appContext = context.applicationContext ?: context
        foregroundContext.set(appContext)
        ensureForegroundListenerRegistered()
        val previous = pendingConfirmation.getAndSet(PendingConfirmation(sessionId, Intent(launchIntent)))
        if (previous != null && previous.sessionId != sessionId && previous.sessionId != INVALID_SESSION_ID) {
            runCatching { appContext.packageManager.packageInstaller.abandonSession(previous.sessionId) }
        }
        AppSelfUpdateInstallNotifications.showPendingConfirmation(context, sessionId, launchIntent)
    }

    /** Launches any retained confirmation intent in the foreground and clears its notification. */
    fun resumePendingConfirmation(context: Context): Boolean {
        val pending = pendingConfirmation.getAndSet(null) ?: return false
        AppSelfUpdateInstallNotifications.cancelPendingConfirmation(context)
        val hasLiveSession =
            pending.sessionId == INVALID_SESSION_ID ||
                runCatching { context.packageManager.packageInstaller.getSessionInfo(pending.sessionId) != null }
                    .getOrDefault(false)
        return hasLiveSession && launchRetainedConfirmation(context, pending)
    }

    private fun launchRetainedConfirmation(
        context: Context,
        pending: PendingConfirmation,
    ): Boolean =
        try {
            context.startActivity(pending.launchIntent)
            true
        } catch (_: SecurityException) {
            retainPendingConfirmation(context, pending.sessionId, pending.launchIntent)
            false
        } catch (_: Exception) {
            if (pending.sessionId != INVALID_SESSION_ID) {
                runCatching { context.packageManager.packageInstaller.abandonSession(pending.sessionId) }
            }
            reportInstallFailure(context)
            false
        }

    /** Clears a retained confirmation if it belongs to [sessionId] and dismisses its notification. */
    fun clearSession(
        context: Context,
        sessionId: Int,
    ) {
        val current = pendingConfirmation.get()
        if (current != null && (sessionId == INVALID_SESSION_ID || current.sessionId == sessionId)) {
            pendingConfirmation.compareAndSet(current, null)
            AppSelfUpdateInstallNotifications.cancelPendingConfirmation(context)
        }
    }

    /** Registers or clears the active flow listener notified on post-confirmation install failures. */
    fun setFailureListener(listener: (() -> Unit)?) {
        failureListener.set(listener)
    }

    /** Reports a post-confirmation install failure to the active flow and the app-updates channel. */
    fun reportInstallFailure(context: Context) {
        failureListener.get()?.let { listener -> runCatching { listener() } }
        AppSelfUpdateInstallNotifications.showInstallFailure(context)
    }

    /** Clears process-local callback state. */
    fun clear() {
        pendingConfirmation.set(null)
        foregroundContext.set(null)
        failureListener.set(null)
    }

    private fun ensureForegroundListenerRegistered() {
        if (foregroundListenerRegistered.compareAndSet(false, true)) {
            AppUpdateForegroundState.addForegroundListener {
                foregroundContext.get()?.let(::resumePendingConfirmation)
            }
        }
    }
}
