package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HistoryBackupStatus
import dev.ipf.whitenoise.android.state.HistoryBackupsController
import dev.ipf.whitenoise.android.state.RecoveryWordsSetup
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Sensitive History backups actions gated behind a CryptoObject-bound device-credential challenge (#5395). */
internal enum class HistoryBackupAuthAction {
    Setup,
    RotateWords,
    RevealWords,
    TurnOff,
}

/** One-shot CryptoObject-bound biometric-or-PIN gate for History backups setup, reveal, rotation and turn-off. */
internal interface HistoryBackupsActionAuth {
    /** Requests fresh authentication for [action] and runs [onAuthenticated] only while [canCommit] remains true. */
    fun authorize(
        action: HistoryBackupAuthAction,
        canCommit: () -> Boolean = { true },
        onAuthenticated: () -> Unit,
    )

    /** Retires consent and cancels any pending challenge so a late callback cannot run. */
    fun cancel() = Unit

    /** Retires consent like [cancel], and tells the user a pending challenge was interrupted by a stop. */
    fun interrupt() = cancel()
}

/**
 * Coordinates per-action [RawKeyExportAuthentication] challenges for History backups. Retires consent on [cancel] and
 * when switching between actions, while preserving the active challenge on duplicate taps of the same action.
 */
internal class HistoryBackupsActionGate(
    private val challengeFor: (HistoryBackupAuthAction) -> RawKeyExportAuthentication,
    private val allChallenges: () -> Iterable<RawKeyExportAuthentication>,
    private val canAuthorize: () -> Boolean,
) : HistoryBackupsActionAuth {
    private var consent = Any()
    private var activeAction: HistoryBackupAuthAction? = null

    override fun authorize(
        action: HistoryBackupAuthAction,
        canCommit: () -> Boolean,
        onAuthenticated: () -> Unit,
    ) {
        if (!canAuthorize() || !canCommit()) return
        if (activeAction != null && activeAction != action) cancel()
        activeAction = action
        val currentConsent = consent
        challengeFor(action).request {
            if (consent === currentConsent && canAuthorize() && canCommit()) {
                onAuthenticated()
            }
        }
    }

    override fun cancel() {
        consent = Any()
        activeAction = null
        allChallenges().forEach(RawKeyExportAuthentication::cancel)
    }

    /** Retires consent and interrupts the pending challenge, which reports the interruption. */
    override fun interrupt() {
        consent = Any()
        activeAction = null
        allChallenges().forEach(RawKeyExportAuthentication::interrupt)
    }
}

/**
 * Remembers the CryptoObject-bound device-credential gate scoped to [ownerKey] and [setup]. A pending challenge is
 * interrupted on `ON_STOP`, which tells the user why, and cancelled on disposal, setup transitions, and account
 * teardown or App Lock.
 */
@Composable
internal fun rememberHistoryBackupsActionAuth(
    appState: WhiteNoiseAppState,
    ownerKey: Pair<String?, Int>,
    setup: RecoveryWordsSetup?,
    challengesOverride: Map<HistoryBackupAuthAction, RawKeyExportAuthentication>? = null,
): HistoryBackupsActionAuth {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onFailed = { message: Int -> appState.present(message) }
    val setupChallenge = rememberDeviceCredentialChallenge(R.string.history_backups_setup_auth_title, onFailed)
    val rotateChallenge =
        rememberDeviceCredentialChallenge(R.string.history_backups_new_words_auth_title, onFailed)
    val revealChallenge = rememberDeviceCredentialChallenge(R.string.history_backups_reveal_auth_title, onFailed)
    val turnOffChallenge =
        rememberDeviceCredentialChallenge(R.string.history_backups_turn_off_auth_title, onFailed)
    val defaultChallenges =
        remember(setupChallenge, rotateChallenge, revealChallenge, turnOffChallenge) {
            mapOf(
                HistoryBackupAuthAction.Setup to setupChallenge,
                HistoryBackupAuthAction.RotateWords to rotateChallenge,
                HistoryBackupAuthAction.RevealWords to revealChallenge,
                HistoryBackupAuthAction.TurnOff to turnOffChallenge,
            )
        }
    val challenges = challengesOverride ?: defaultChallenges
    val auth =
        remember(appState, ownerKey, lifecycle, challenges) {
            HistoryBackupsActionGate(
                challengeFor = { action -> checkNotNull(challenges[action]) },
                allChallenges = { challenges.values },
                canAuthorize = {
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        appState.activeAccountRef == ownerKey.first &&
                        appState.runtimeGeneration == ownerKey.second &&
                        !appState.appLock.screenVisible &&
                        !appState.signOutInProgress &&
                        !appState.wipeInProgress
                },
            )
        }
    DisposableEffect(auth) { onDispose(auth::cancel) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { auth.interrupt() }
    LaunchedEffect(setup) { auth.cancel() }
    LaunchedEffect(appState.signOutInProgress, appState.wipeInProgress, appState.appLock.screenVisible) {
        if (appState.signOutInProgress || appState.wipeInProgress || appState.appLock.screenVisible) {
            auth.cancel()
        }
    }
    return auth
}

/** Wires History backups UI callbacks so setup, rotation, phrase reveal and turn-off require verified credentials. */
@Composable
internal fun rememberHistoryBackupsActions(
    controller: HistoryBackupsController,
    auth: HistoryBackupsActionAuth,
): HistoryBackupsActions =
    remember(controller, auth) {
        HistoryBackupsActions(
            onTurnOn = {
                auth.authorize(
                    action = HistoryBackupAuthAction.Setup,
                    canCommit = { controller.state.value.setup == null && controller.state.value.running == null },
                    onAuthenticated = controller::beginSetup,
                )
            },
            onRotateWords = {
                auth.authorize(
                    action = HistoryBackupAuthAction.RotateWords,
                    canCommit = { controller.state.value.setup == null && controller.state.value.running == null },
                    onAuthenticated = controller::beginSetup,
                )
            },
            onRevealWords = { onRevealed ->
                val snapshot = controller.state.value
                val setup = snapshot.setup
                if (setup != null && !setup.confirming && snapshot.running == null) {
                    auth.authorize(
                        action = HistoryBackupAuthAction.RevealWords,
                        canCommit = {
                            val live = controller.state.value
                            live.setup === setup && !setup.confirming && live.running == null
                        },
                        onAuthenticated = onRevealed,
                    )
                }
            },
            onWordsWritten = {
                auth.cancel()
                controller.continueToConfirm()
            },
            onConfirm = controller::confirm,
            onCancelSetup = {
                auth.cancel()
                controller.cancelSetup()
            },
            onTurnOff = {
                auth.authorize(
                    action = HistoryBackupAuthAction.TurnOff,
                    canCommit = {
                        controller.state.value.status is HistoryBackupStatus.On &&
                            controller.state.value.running == null
                    },
                    onAuthenticated = controller::turnOff,
                )
            },
            onRestore = controller::beginRestore,
            onCancelRestore = controller::cancelRestore,
            onRetry = controller::refresh,
        )
    }
