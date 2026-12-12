package dev.ipf.whitenoise.android.amber

import android.content.Context
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.MarmotKitException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Verified NIP-55 `get_public_key` response paired with the resolved signer package. */
data class AmberPublicKeyResult(
    val pubkey: String,
    val signerPackage: String,
)

/**
 * Ephemeral signer binding used only during an in-flight login or setup-reconnect handshake
 * before the account is validated and committed to persistent per-account storage.
 */
internal class PendingSignerBinding(
    val packageName: String,
    val certificatePin: String?,
) {
    private val active = AtomicBoolean(true)
    private val signedEvent = AtomicBoolean(false)

    fun isActive(): Boolean = active.get()

    fun hasSignedEvent(): Boolean = signedEvent.get()

    fun markSignedEvent() {
        if (active.get()) signedEvent.set(true)
    }

    fun disarm() {
        active.set(false)
    }
}

/**
 * Entry points for the Amber (NIP-55) external-signer flow, wrapping the
 * protocol layer and the [AmberActivityCoordinator] for callers (AppState) that
 * hold an application [Context].
 */
class AmberSignerController(
    context: Context,
    private val coordinator: AmberActivityCoordinator = AmberActivityCoordinator,
    private val approvalTimeoutMs: Long = AmberExternalSigner.APPROVAL_TIMEOUT_MS,
) {
    private val appContext = context.applicationContext

    fun isSignerInstalled(): Boolean = Nip55.isExternalSignerInstalled(appContext)

    /**
     * Login-time `get_public_key` round trip. A sole grouped-capable Amber is
     * launched directly so its complete permission bundle is owned by Amber's
     * native session; ambiguous, older, or unknown signers retain the serialized
     * relay/chooser. Returns the reported pubkey and verified signer package
     * WITHOUT persisting the binding yet; callers must commit the per-account
     * binding via [commitSignerBinding] only after pubkey validation and account
     * commit/match succeed.
     *
     * BLOCKING: run this off the main thread (it blocks on the coordinator while
     * the launcher runs on the main thread). Throws a typed [MarmotKitException]
     * on rejection / unavailability so the caller keeps the user in the flow.
     */
    fun requestPublicKey(): AmberPublicKeyResult =
        requestPublicKey(targetSignerPackage = null, expectedCertificatePin = null)

    /**
     * `get_public_key` round trip that targets [targetSignerPackage] directly when an existing
     * account binding is already pinned, enforcing [expectedCertificatePin] before and after launch.
     */
    internal fun requestPublicKey(
        targetSignerPackage: String?,
        expectedCertificatePin: String?,
    ): AmberPublicKeyResult {
        requirePublicKeyTarget(targetSignerPackage, expectedCertificatePin)
        val requestId = UUID.randomUUID().toString()
        val explicitPackage = targetSignerPackage ?: Nip55.soleGroupedLoginSignerPackage(appContext)
        val allowGrouping =
            if (targetSignerPackage != null) {
                Nip55.supportsGroupedApprovals(appContext, targetSignerPackage)
            } else {
                explicitPackage != null
            }
        val intent =
            Nip55.buildGetPublicKeyIntent(requestId).apply {
                explicitPackage?.let(::setPackage)
            }
        val outcome =
            coordinator.awaitApproval(
                intent,
                approvalTimeoutMs,
                requestId,
                allowGrouping = allowGrouping,
                expectedCertificatePin = expectedCertificatePin,
            )
        if (outcome !is AmberActivityCoordinator.Outcome.Completed) throw approvalFailure(outcome)
        return verifyPublicKeyTarget(parsePublicKey(outcome), targetSignerPackage, expectedCertificatePin)
    }

    private fun requirePublicKeyTarget(
        targetSignerPackage: String?,
        expectedCertificatePin: String?,
    ) {
        val available =
            if (targetSignerPackage != null) {
                Nip55.isSignerPackageAvailable(appContext, targetSignerPackage)
            } else {
                isSignerInstalled()
            }
        if (!available) throw MarmotKitException.ExternalSignerUnavailable("")
        val certInvalid =
            targetSignerPackage != null &&
                expectedCertificatePin != null &&
                !Nip55.verifyExpectedSignerCertificate(appContext, targetSignerPackage, expectedCertificatePin)
        if (certInvalid) throw MarmotKitException.Runtime("could not verify the signer app")
    }

    private fun verifyPublicKeyTarget(
        result: AmberPublicKeyResult,
        targetSignerPackage: String?,
        expectedCertificatePin: String?,
    ): AmberPublicKeyResult {
        if (targetSignerPackage != null && result.signerPackage != targetSignerPackage) {
            throw MarmotKitException.Runtime("signer package mismatch")
        }
        val certInvalid =
            expectedCertificatePin != null &&
                !Nip55.verifyExpectedSignerCertificate(appContext, result.signerPackage, expectedCertificatePin)
        if (certInvalid) throw MarmotKitException.Runtime("could not verify the signer app")
        return result
    }

    private fun approvalFailure(outcome: AmberActivityCoordinator.Outcome): MarmotKitException =
        when (outcome) {
            AmberActivityCoordinator.Outcome.TimedOut -> MarmotKitException.ExternalSignerRejected()
            AmberActivityCoordinator.Outcome.NoForegroundActivity,
            AmberActivityCoordinator.Outcome.AdmissionUnavailable,
            -> MarmotKitException.ExternalSignerUnavailable("")
            is AmberActivityCoordinator.Outcome.Completed -> MarmotKitException.Runtime("unexpected signer outcome")
        }

    private fun parsePublicKey(outcome: AmberActivityCoordinator.Outcome.Completed): AmberPublicKeyResult =
        when (
            val parsed =
                parseActivityResult(
                    SignerOp.GetPublicKey,
                    outcome.resultOk,
                    rejected = readRejectedIntentExtra(outcome.data),
                    resultExtra = outcome.data?.getStringExtra(Nip55.EXTRA_RESULT),
                    eventExtra = outcome.data?.getStringExtra(Nip55.EXTRA_EVENT),
                    packageExtra = outcome.data?.getStringExtra(Nip55.EXTRA_PACKAGE),
                )
        ) {
            is ActivityResultOutcome.PublicKey -> {
                val handledPackage = outcome.data?.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE)
                trustedSignerPackageFailureReason(handledPackage, parsed.packageName)?.let { reason ->
                    throw MarmotKitException.Runtime(reason)
                }
                val signerPackage = checkNotNull(handledPackage)
                if (Nip55.readSignerCertificatePin(appContext, signerPackage) == null) {
                    throw MarmotKitException.Runtime("could not verify the signer app")
                }
                AmberPublicKeyResult(pubkey = parsed.pubkey, signerPackage = signerPackage)
            }
            ActivityResultOutcome.Rejected -> throw MarmotKitException.ExternalSignerRejected()
            is ActivityResultOutcome.Malformed -> throw MarmotKitException.Runtime(parsed.reason)
            is ActivityResultOutcome.Value -> throw MarmotKitException.Runtime("unexpected signer response")
        }

    /** Captures an in-memory pin for an in-flight login handshake without touching persisted prefs. */
    internal fun createPendingBinding(signerPackage: String): PendingSignerBinding =
        PendingSignerBinding(signerPackage, Nip55.readSignerCertificatePin(appContext, signerPackage))

    /** Persists [signerPackage] and its certificate pin for [accountPubkeyHex] after account validation. */
    fun commitSignerBinding(
        accountPubkeyHex: String,
        signerPackage: String,
    ): Boolean = Nip55.saveSignerPackage(appContext, accountPubkeyHex, signerPackage)

    /** A signer bound to [accountPubkeyHex] (the account's own key, hex). */
    fun buildSigner(accountPubkeyHex: String): ExternalAccountSignerFfi =
        AmberExternalSigner(
            appContext = appContext,
            accountPubkey = accountPubkeyHex,
            coordinator = coordinator,
            approvalTimeoutMs = approvalTimeoutMs,
        )

    /** A signer bound to [accountPubkeyHex] using [pendingBinding] only while the login handshake is active. */
    internal fun buildSigner(
        accountPubkeyHex: String,
        pendingBinding: PendingSignerBinding?,
    ): ExternalAccountSignerFfi =
        AmberExternalSigner(
            appContext = appContext,
            accountPubkey = accountPubkeyHex,
            coordinator = coordinator,
            approvalTimeoutMs = approvalTimeoutMs,
            pendingBinding = pendingBinding,
        )

    companion object {
        fun isSignerInstalled(context: Context): Boolean = Nip55.isExternalSignerInstalled(context)
    }
}
