package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.releaseSecureFlag
import dev.ipf.whitenoise.android.ui.common.retainSecureFlag

/** The screenshot preference and App Lock state the in-app camera applies to its own window. */
internal interface ConversationCameraPrivacyPolicy {
    /** The chat-screenshot preference MainActivity applies to its window. */
    val allowScreenshots: Boolean

    /** Whether App Lock protects the app, so a background snapshot must not show the viewfinder. */
    val lockRequired: Boolean

    /** Whether the App Lock screen covers the app or is still deciding. */
    val lockVisible: Boolean

    /** Runs App Lock's foreground decision for a return to the camera from the background. */
    fun evaluateReturn()
}

private class AppStateCameraPrivacyPolicy(
    private val appState: WhiteNoiseAppState,
) : ConversationCameraPrivacyPolicy {
    override val allowScreenshots: Boolean get() = appState.allowChatScreenshotsInChats
    override val lockRequired: Boolean get() = appState.appLock.shouldSecureWindowWhileBackgrounded()
    override val lockVisible: Boolean get() = appState.appLock.screenVisible

    override fun evaluateReturn() = appState.appLock.maybeShowForForeground()
}

/** Survives a configuration change, so only a real return from the background, or a process restore, asks App Lock. */
internal class ConversationCameraReturnState : ViewModel() {
    var created = false
    var returning = false
}

/**
 * Applies MainActivity's window policy to the camera, which runs above a stopped MainActivity and so never passes
 * through its foreground hooks. The chat-screenshot preference sets FLAG_SECURE; while App Lock is required the
 * window stays secure from pause until the next resume, so Recents never captures the viewfinder. Returning from
 * the background, including a process restore, runs the App Lock decision, and the camera closes when the lock
 * shows, leaving MainActivity to show it.
 */
internal class ConversationCameraPrivacyGuard private constructor(
    private val activity: ComponentActivity,
    private val policy: ConversationCameraPrivacyPolicy,
    private val state: ConversationCameraReturnState,
) : DefaultLifecycleObserver {
    private var preferenceFlagRetained = false
    private var lockFlagRetained = false

    override fun onStart(owner: LifecycleOwner) {
        applyPreference()
        if (state.returning) {
            state.returning = false
            policy.evaluateReturn()
        }
        closeIfLocked()
    }

    override fun onResume(owner: LifecycleOwner) {
        applyPreference()
        if (!closeIfLocked() && !activity.isFinishing) releaseLockFlag()
    }

    override fun onPause(owner: LifecycleOwner) {
        if (policy.lockRequired) retainLockFlag()
    }

    override fun onStop(owner: LifecycleOwner) {
        if (policy.lockRequired) retainLockFlag()
        if (!activity.isChangingConfigurations && !activity.isFinishing) state.returning = true
    }

    override fun onDestroy(owner: LifecycleOwner) {
        releaseLockFlag()
        if (preferenceFlagRetained) activity.window.releaseSecureFlag()
        preferenceFlagRetained = false
    }

    /** Closes the camera, its window kept secure, while the App Lock screen shows; MainActivity then shows it. */
    private fun closeIfLocked(): Boolean {
        if (!policy.lockVisible) return false
        retainLockFlag()
        if (!activity.isFinishing) activity.finish()
        return true
    }

    private fun applyPreference() {
        val secure = !policy.allowScreenshots
        if (secure == preferenceFlagRetained) return
        if (secure) activity.window.retainSecureFlag() else activity.window.releaseSecureFlag()
        preferenceFlagRetained = secure
    }

    private fun retainLockFlag() {
        if (lockFlagRetained) return
        activity.window.retainSecureFlag()
        lockFlagRetained = true
    }

    private fun releaseLockFlag() {
        if (!lockFlagRetained) return
        activity.window.releaseSecureFlag()
        lockFlagRetained = false
    }

    companion object {
        /**
         * Installs the guard from [activity]'s onCreate, before it sets content. Returns false when the camera is
         * already closing for App Lock, so the caller neither composes it nor starts the camera.
         */
        fun install(
            activity: ComponentActivity,
            restored: Boolean,
            policy: ConversationCameraPrivacyPolicy =
                AppStateCameraPrivacyPolicy((activity.application as WhiteNoiseApplication).appState),
        ): Boolean {
            val state = ViewModelProvider(activity)[ConversationCameraReturnState::class.java]
            // A restore without retained state is a new process, so the app was in the background.
            val newProcess = restored && !state.created
            state.created = true
            val guard = ConversationCameraPrivacyGuard(activity, policy, state)
            guard.applyPreference()
            activity.lifecycle.addObserver(guard)
            if (newProcess) policy.evaluateReturn()
            return !guard.closeIfLocked()
        }
    }
}
