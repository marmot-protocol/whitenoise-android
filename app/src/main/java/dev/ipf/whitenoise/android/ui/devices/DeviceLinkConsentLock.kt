package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.whitenoise.android.R

/**
 * The approving device's unlock for one link request: the emoji it unlocked, and why the request is locked when it
 * is. The unlock is tied to the emoji, so it lasts while competing requests briefly take the request out of
 * comparison and returns only for the same emoji. The reason is saved state, so a recreated activity, as after a
 * dark mode change during the prompt, still shows it (#6219).
 */
@Stable
internal class DeviceLinkConsentLock(
    failureState: MutableState<CredentialOutcome?>,
    relockedState: MutableState<Boolean>,
) {
    /** The emoji the user unlocked for this request, or null while it is locked. */
    var unlockedCode by mutableStateOf<List<DeviceLinkEmojiFfi>?>(null)
        private set

    private var failure by failureState
    private var relocked by relockedState

    /** Why the request is locked, or null before the first attempt and after an unlock. */
    @get:StringRes
    val message: Int?
        get() = failure?.failureMessage ?: R.string.link_consent_relocked.takeIf { relocked }

    /**
     * Records how the unlock for [code] ended. It unlocks only when [outcome] allows the action and the request
     * [canReveal] still. A verified result that arrives too late counts as interrupted.
     */
    fun settle(
        outcome: CredentialOutcome,
        code: List<DeviceLinkEmojiFfi>,
        canReveal: Boolean,
    ) {
        val revealed = outcome.allowsAction && canReveal
        relocked = false
        unlockedCode = code.takeIf { revealed }
        failure =
            when {
                revealed -> null
                outcome.allowsAction -> CredentialOutcome.Interrupted
                else -> outcome
            }
    }

    /** Locks the request again because the app stopped, and says so when it had been unlocked. */
    fun relock() {
        if (unlockedCode != null) relocked = true
        unlockedCode = null
    }
}

/** Remembers the unlock for request [promptId], keeping its reason across a recreated activity. */
@Composable
internal fun rememberDeviceLinkConsentLock(promptId: String): DeviceLinkConsentLock {
    val failure = rememberSaveable(promptId) { mutableStateOf<CredentialOutcome?>(null) }
    val relocked = rememberSaveable(promptId) { mutableStateOf(false) }
    return remember(failure, relocked) { DeviceLinkConsentLock(failure, relocked) }
}
