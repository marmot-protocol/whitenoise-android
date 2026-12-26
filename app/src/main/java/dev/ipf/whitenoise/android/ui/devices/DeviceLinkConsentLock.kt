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
 * What the approving device's consent page says about one request's unlock: why the last attempt did not go through,
 * and whether leaving the app locked the request again. It holds the explanation only, never the unlock, so the
 * request host keeps it while App Lock hides the page, and the page still asks for a fresh unlock when it returns.
 */
@Stable
internal class DeviceLinkConsentNotes(
    failureState: MutableState<CredentialOutcome?>,
    relockedState: MutableState<Boolean>,
) {
    /** Why the last unlock did not go through, or null before the first attempt and after an unlock. */
    var failure by failureState

    /** Whether leaving the app locked the request again after it had been unlocked. */
    var relocked by relockedState
}

/**
 * Remembers the consent page's notes for request [promptId], saved so a recreated activity still shows them. Called
 * above App Lock, as the request host does, they also outlast the page while the lock hides it (#6219).
 */
@Composable
internal fun rememberDeviceLinkConsentNotes(promptId: String): DeviceLinkConsentNotes {
    val failure = rememberSaveable(promptId) { mutableStateOf<CredentialOutcome?>(null) }
    val relocked = rememberSaveable(promptId) { mutableStateOf(false) }
    return remember(failure, relocked) { DeviceLinkConsentNotes(failure, relocked) }
}

/**
 * The approving device's unlock for one link request: the emoji it unlocked, and why the request is locked when it
 * is. The unlock is tied to the emoji, so it lasts while competing requests briefly take the request out of
 * comparison and returns only for the same emoji. Why it is locked lives in [notes], which outlast the page, so a
 * recreated activity, as after a dark mode change during the prompt, or App Lock hiding the page still shows it.
 * The unlock itself ends with the page (#6219).
 */
@Stable
internal class DeviceLinkConsentLock(
    private val notes: DeviceLinkConsentNotes,
) {
    /** The emoji the user unlocked for this request, or null while it is locked. */
    var unlockedCode by mutableStateOf<List<DeviceLinkEmojiFfi>?>(null)
        private set

    /** Why the request is locked, or null before the first attempt and after an unlock. */
    @get:StringRes
    val message: Int?
        get() = notes.failure?.failureMessage ?: R.string.link_consent_relocked.takeIf { notes.relocked }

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
        notes.relocked = false
        unlockedCode = code.takeIf { revealed }
        notes.failure =
            when {
                revealed -> null
                outcome.allowsAction -> CredentialOutcome.Interrupted
                else -> outcome
            }
    }

    /** Locks the request again because the app stopped, and says so when it had been unlocked. */
    fun relock() {
        if (unlockedCode != null) notes.relocked = true
        unlockedCode = null
    }
}

/** Remembers one consent page's unlock, which starts locked and explains itself through [notes]. */
@Composable
internal fun rememberDeviceLinkConsentLock(notes: DeviceLinkConsentNotes): DeviceLinkConsentLock =
    remember(notes) {
        DeviceLinkConsentLock(notes)
    }
