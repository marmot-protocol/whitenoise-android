package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface

/** App-owned state and runtime hooks that push-wake recovery reads without owning. */
internal interface PushWakeRecoveryHost {
    val activeAccountRef: String?
    val runtimeGeneration: Int
    val phase: AppPhase
    val appInForeground: Boolean
    val bootstrapCompleted: Boolean
    val networkNotificationRecoverySuppressed: Boolean
    val validatedConnectivityRecoveryGeneration: Long
    val networkRecoveryActive: Boolean

    /** Captures the active validated connectivity generation before suspending work. */
    fun captureNetworkGeneration(): Long

    /** Returns whether [generation] still matches the current validated connectivity generation. */
    fun isNetworkGenerationCurrent(generation: Long): Boolean

    /** Records that the startup relay catch-up phase has completed. */
    fun recordStartupRelayCatchUpReady()

    /** Runs long-running catch-up work on the isolated transfer lane. */
    suspend fun <T> marmotTransfer(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T

    /** Returns the current notification runtime recovery generation. */
    fun notificationRuntimeRecoveryGeneration(): Long

    /** Returns whether notification runtime recovery is still allowed for [generation]. */
    fun notificationRuntimeRecoveryAllowed(generation: Long): Boolean

    /** Ensures the notification runtime is running and awaits any in-flight push drain. */
    suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain(): Boolean

    /** Ensures the notification runtime is started before issuing native catch-up. */
    suspend fun ensureNotificationRuntimeStarted(): Boolean

    /** Syncs native push registration if the active delivery mode requires it. */
    suspend fun syncNativePushRegistrationIfEnabled(): Boolean

    /** Returns whether native push registration is already confirmed for [token]. */
    suspend fun isNativePushAlreadySyncedForCurrentToken(token: String): Boolean = false
}
