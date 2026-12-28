package dev.ipf.whitenoise.android.maestro

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.ui.common.PeerKeyCard
import dev.ipf.whitenoise.android.ui.common.PeerKeyHeaderActions
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarningState
import dev.ipf.whitenoise.android.ui.conversation.composer.UpgradeComposerNotice
import dev.ipf.whitenoise.android.ui.devices.RejectSignInDialog
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatusSection
import dev.ipf.whitenoise.android.ui.settings.CurrentKeyPackageSlotCard
import dev.ipf.whitenoise.android.ui.settings.KeyPackageCurrentSlot
import dev.ipf.whitenoise.android.ui.settings.KeyPackageKind

/** Route real production dialogs to bounded callbacks. No account is created, trusted, dismissed or linked. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroTrustPresentation(fixture: MaestroPresentationFixture) {
    when (fixture.scenario) {
        "modal-trust-peer" -> {
            val notice = remember { changedContactKey(held = true) }
            PeerKeyCard(notice, "npub1" + "a".repeat(58), busy = false, failed = false) {
                check(it == PeerKeyDecision.CONFIRM)
                fixture.finish("peer-confirm")
            }
        }
        "modal-trust-peer-hide" -> {
            val notice = remember { changedContactKey(held = false) }
            PeerKeyCard(notice, "npub1" + "a".repeat(58), busy = false, failed = false, contactName = "Ada") {
                check(it == PeerKeyDecision.DISMISS)
                fixture.finish("peer-hide-changed")
            }
        }
        "modal-trust-peer-missing" -> MissingPeerKeyPresentation(fixture)
        "modal-trust-key-package-menu" -> KeyPackageSlotMenuPresentation(fixture)
        "modal-trust-upgrade" ->
            UpgradeComposerNotice(ReInitSuccessorStatusFfi.NOT_RECEIVED, busy = false) {
                fixture.finish("upgrade-dismiss")
            }
        "modal-trust-chat-info-relay-recovery" ->
            ChatEncryptionStatusSection(
                ChatEncryptionStatus.UPGRADED_NOT_RECEIVED,
                onOpenAccountRelays = { fixture.finish("chat-info-relays") },
            )
        "modal-trust-signin" ->
            RejectSignInDialog(
                onReject = { fixture.finish("sign-in-reject") },
                onDismiss = { error("The rejection must be confirmed") },
            )
        else -> error("Unknown trust presentation")
    }
}

/** Exercise the real current-slot overflow menu with a disposable delete callback. */
@Composable
@Suppress("FunctionNaming")
private fun KeyPackageSlotMenuPresentation(fixture: MaestroPresentationFixture) {
    val slot = remember { sampleDeletableSlot() }
    CurrentKeyPackageSlotCard(slot = slot, actionsEnabled = true) { target ->
        check(target.eventIdHex == slot.eventIdHex)
        fixture.finish("key-package-delete-selected")
    }
}

/** Deterministic current-device quantum-safe slot with a valid relay deletion target. */
private fun sampleDeletableSlot(): KeyPackageCurrentSlot {
    val eventIdHex = "aa".repeat(32)
    val record =
        AccountKeyPackageFfi(
            accountRef = "fixture",
            accountIdHex = "12".repeat(32),
            keyPackageId = "slot-pq",
            keyPackageRefHex = "34".repeat(32),
            eventIdHex = eventIdHex,
            publishedAt = 1_700_000_100uL,
            keyPackageBytes = 2400uL,
            sourceRelays = listOf("wss://relay.example"),
            local = true,
            relay = true,
        )
    return KeyPackageCurrentSlot(
        ciphersuite = 0x0020u,
        kind = KeyPackageKind.QUANTUM_SAFE,
        primary = false,
        slotIdHex = "22".repeat(16),
        published = true,
        eventIdHex = eventIdHex,
        publishedAt = 1_700_000_100uL,
        replacementPending = false,
        accountPqKeyHashHex = "ee".repeat(32),
        keyPackageBytes = record.keyPackageBytes,
        sourceRelays = record.sourceRelays,
        matchedEntry = AccountKeyPackageInventoryEntryFfi(record, AccountKeyPackageLocalStateFfi.CURRENT),
    )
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
                check(decision == PeerKeyDecision.DISMISS)
                completed()
                fixture.finish("peer-hide-missing")
            }
        }
    Row { PeerKeyHeaderActions(warning, capacity = 1) {} }
}

/** Use different fingerprints to make the observed proof distinguishable from the previous pin. */
private fun changedContactKey(held: Boolean = false) =
    PeerKeyNotice(
        PeerPqKeyAlertFfi(
            accountIdHex = "a".repeat(64),
            observedPqKeyHashHex = "b".repeat(64),
            pinnedPqKeyHashHex = "c".repeat(64),
            groupIdHex = "d".repeat(64),
            leafIndex = 1u,
            source = if (held) PeerPqKeyAlertSourceFfi.WELCOME else PeerPqKeyAlertSourceFfi.COMMIT,
            firstSeenAt = 10uL,
        ),
        held = held,
    )
