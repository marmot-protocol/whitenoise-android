package dev.ipf.whitenoise.android.maestro

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.ui.common.PeerKeyCard
import dev.ipf.whitenoise.android.ui.common.PeerKeyHeaderActions
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarningState
import dev.ipf.whitenoise.android.ui.conversation.composer.UpgradeComposerNotice
import dev.ipf.whitenoise.android.ui.devices.SignInReviewDialog

/** Route real production dialogs to bounded callbacks. No account is created, trusted, dismissed or linked. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroTrustPresentation(fixture: MaestroPresentationFixture) {
    when (fixture.scenario) {
        "modal-trust-peer" -> {
            val notice = remember { changedContactKey() }
            PeerKeyCard(notice, "npub1" + "a".repeat(58), busy = false, failed = false) {
                check(it == PeerKeyDecision.CONFIRM)
                fixture.finish("peer-confirm")
            }
        }
        "modal-trust-peer-missing" -> MissingPeerKeyPresentation(fixture)
        "modal-trust-upgrade" ->
            UpgradeComposerNotice(ReInitSuccessorStatusFfi.NOT_RECEIVED, busy = false) {
                fixture.finish("upgrade-dismiss")
            }
        "modal-trust-signin" ->
            SignInReviewDialog(
                signIn = remember { otherKeySignIn() },
                onAnswer = {
                    check(it == SignInResponseFfi.REJECT)
                    fixture.finish("sign-in-reject")
                },
                onClose = { error("The rejection warning must return to sign-in review") },
            )
        else -> error("Unknown trust presentation")
    }
}

/** Exercise the real header warning and review with a disposable callback that cannot grant trust. */
@Composable
@Suppress("FunctionNaming")
private fun MissingPeerKeyPresentation(fixture: MaestroPresentationFixture) {
    val warning =
        remember(fixture) {
            val changed = changedContactKey()
            val missing = changed.copy(alert = changed.alert.copy(observedPqKeyHashHex = null))
            PeerKeyWarningState(
                presentation = missing to ("npub1" + "a".repeat(58)),
                contactName = "Ada",
                busy = false,
                readFailed = false,
                readChecking = false,
                decisionFailed = false,
                retry = { error("A successful observation cannot be retried") },
            ) { decision, completed ->
                check(decision == PeerKeyDecision.CONFIRM)
                completed()
                fixture.finish("peer-confirm-missing")
            }
        }
    Row { PeerKeyHeaderActions(warning, capacity = 1) {} }
}

/** Use different fingerprints to make the observed proof distinguishable from the previous pin. */
private fun changedContactKey() =
    PeerKeyNotice(
        PeerPqKeyAlertFfi(
            accountIdHex = "a".repeat(64),
            observedPqKeyHashHex = "b".repeat(64),
            pinnedPqKeyHashHex = "c".repeat(64),
            groupIdHex = "d".repeat(64),
            leafIndex = 1u,
            source = PeerPqKeyAlertSourceFfi.COMMIT,
            firstSeenAt = 10uL,
        ),
        held = false,
    )

/** A synthetic unrecognized sign-in lets the runner exercise the rejection warning without another account. */
private fun otherKeySignIn() =
    UnrecognizedSignInFfi(
        slotIdHex = "ab".repeat(32),
        client = "White Noise",
        appearedAt = 1_790_000_000uL,
        lastSeenAt = 1_790_000_000uL,
        beforeThisDevice = false,
        signedIn = true,
        state = UnrecognizedSignInStateFfi.PROMPT,
        linkedBySlotIdHex = null,
        previouslyLinkedHere = false,
        otherPqKey = true,
    )
