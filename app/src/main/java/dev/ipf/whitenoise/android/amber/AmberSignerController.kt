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

    fun isActive(): Boolean = active.get()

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
    fun requestPublicKey(): AmberPublicKeyResult = requestPublicKey(allowGrouping = true)

    /** The relay tags even an empty cancellation so an abandoned approval cannot reject the next attempt. */
    internal fun requestCancellablePublicKey(): AmberPublicKeyResult = requestPublicKey(allowGrouping = false)

    private fun requestPublicKey(allowGrouping: Boolean): AmberPublicKeyResult {
        if (!isSignerInstalled()) throw MarmotKitException.ExternalSignerUnavailable("")
        val requestId = UUID.randomUUID().toString()
        val groupedSignerPackage = Nip55.soleGroupedLoginSignerPackage(appContext)
        val intent =
            Nip55.buildGetPublicKeyIntent(requestId).apply {
                groupedSignerPackage?.let(::setPackage)
            }
        val outcome =
            coordinator.awaitApproval(
                intent,
                approvalTimeoutMs,
                requestId,
                allowGrouping = allowGrouping && groupedSignerPackage != null,
            )
        if (outcome is AmberActivityCoordinator.Outcome.Completed) return parsePublicKey(outcome)
        throw approvalFailure(outcome)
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
