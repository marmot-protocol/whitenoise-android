package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.Intent
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.MarmotKitException
import java.util.UUID

/**
 * NIP-55 (Amber) implementation of the engine's [ExternalAccountSignerFfi].
 *
 * Generated contract implemented here:
 * ```
 * fun publicKey(): String
 * fun signEvent(unsignedEventJson: String): String            // returns SIGNED event JSON
 * fun nip04Encrypt(publicKey: String, content: String): String
 * fun nip04Decrypt(publicKey: String, encryptedContent: String): String
 * fun nip44Encrypt(publicKey: String, content: String): String
 * fun nip44Decrypt(publicKey: String, payload: String): String
 * ```
 * The engine calls each method SYNCHRONOUSLY on a background worker thread and
 * expects a value or a thrown [MarmotKitException] (the UniFFI callback shim
 * lowers `MarmotKitException` to a typed error; any other throwable becomes an
 * untyped "unexpected error"). Each method therefore tries Amber's
 * ContentResolver interface first — answerable in the background once the user
 * granted "remember" — and falls back to a foreground Intent prompt via
 * [AmberActivityCoordinator], which blocks only this worker thread.
 *
 * [accountPubkey] is the signer account's OWN key (hex). For the crypto methods
 * the engine passes the COUNTERPARTY as `publicKey`; the account's own key is
 * always sent as `current_user`.
 *
 * User cancellation or rejection maps to [MarmotKitException.ExternalSignerRejected].
 * A prompt that timed out maps to [MarmotKitException.ExternalSignerUnanswered]. Pre-launch admission expiry,
 * the absence of a foreground Activity, or a missing saved signer package maps to
 * [MarmotKitException.ExternalSignerUnavailable]; a malformed signer response
 * maps to [MarmotKitException.Runtime].
 */
class AmberExternalSigner internal constructor(
    private val appContext: Context,
    private val accountPubkey: String,
    private val coordinator: AmberActivityCoordinator = AmberActivityCoordinator,
    private val approvalTimeoutMs: Long = APPROVAL_TIMEOUT_MS,
    private val pendingBinding: PendingSignerBinding? = null,
) : ExternalAccountSignerFfi {
    constructor(
        appContext: Context,
        accountPubkey: String,
        coordinator: AmberActivityCoordinator = AmberActivityCoordinator,
        approvalTimeoutMs: Long = APPROVAL_TIMEOUT_MS,
    ) : this(appContext, accountPubkey, coordinator, approvalTimeoutMs, pendingBinding = null)

    override fun publicKey(): String = accountPubkey

    override fun signEvent(unsignedEventJson: String): String = request(SignerOp.SignEvent, content = unsignedEventJson, counterparty = null)

    override fun nip04Encrypt(
        publicKey: String,
        content: String,
    ): String = request(SignerOp.Nip04Encrypt, content = content, counterparty = publicKey)

    override fun nip04Decrypt(
        publicKey: String,
        encryptedContent: String,
    ): String = request(SignerOp.Nip04Decrypt, content = encryptedContent, counterparty = publicKey)

    override fun nip44Encrypt(
        publicKey: String,
        content: String,
    ): String = request(SignerOp.Nip44Encrypt, content = content, counterparty = publicKey)

    override fun nip44Decrypt(
        publicKey: String,
        payload: String,
    ): String = request(SignerOp.Nip44Decrypt, content = payload, counterparty = publicKey)

    private fun request(
        op: SignerOp,
        content: String,
        counterparty: String?,
    ): String {
        val (packageName, expectedPin) =
            resolveVerifiedSignerPackage(appContext, accountPubkey, pendingBinding)
                ?: throw MarmotKitException.ExternalSignerUnavailable(accountPubkey)

        // 1) ContentResolver: background, no prompt once "remember" was granted.
        val args =
            when (op) {
                SignerOp.SignEvent -> arrayOf(content, "", accountPubkey)
                else -> arrayOf(content, counterparty.orEmpty(), accountPubkey)
            }
        requestViaContentResolver(op, packageName, args)?.let { return it }

        if (!Nip55.contentFitsIntentFallbackBudget(content)) {
            throw MarmotKitException.ExternalSignerUnavailable(accountPubkey)
        }

        return requestViaIntent(op, packageName, content, counterparty, expectedPin)
    }

    private fun requestViaContentResolver(
        op: SignerOp,
        packageName: String,
        args: Array<String>,
    ): String? =
        when (val row = Nip55.queryViaContentResolver(appContext, op, packageName, args)) {
            is ContentRowOutcome.Value -> validateSignerValue(op, row.value)
            ContentRowOutcome.Rejected -> throw MarmotKitException.ExternalSignerRejected()
            ContentRowOutcome.Unavailable -> null
        }

    // Intent prompt on the foreground Activity; blocks this worker thread.
    private fun requestViaIntent(
        op: SignerOp,
        packageName: String,
        content: String,
        counterparty: String?,
        expectedCertificatePin: String?,
    ): String {
        val requestId = newRequestId()
        val intent =
            when (op) {
                SignerOp.SignEvent -> Nip55.buildSignEventIntent(packageName, content, requestId, accountPubkey)
                else -> Nip55.buildCryptoIntent(op, packageName, content, counterparty.orEmpty(), accountPubkey, requestId)
            }
        return when (
            val outcome =
                coordinator.awaitApproval(
                    intent,
                    approvalTimeoutMs,
                    requestId,
                    allowGrouping = Nip55.supportsGroupedApprovals(appContext, packageName),
                    expectedCertificatePin = expectedCertificatePin,
                )
        ) {
            is AmberActivityCoordinator.Outcome.Completed ->
                parseCompleted(
                    op = op,
                    data = outcome.data,
                    resultOk = outcome.resultOk,
                    expectedPackageName = packageName,
                    unsignedEventJson = content,
                )
            AmberActivityCoordinator.Outcome.NoForegroundActivity,
            AmberActivityCoordinator.Outcome.AdmissionUnavailable,
            -> throw MarmotKitException.ExternalSignerUnavailable(accountPubkey)
            AmberActivityCoordinator.Outcome.TimedOut ->
                throw MarmotKitException.ExternalSignerUnanswered(accountPubkey)
        }
    }

    private fun parseCompleted(
        op: SignerOp,
        data: Intent?,
        resultOk: Boolean,
        expectedPackageName: String,
        unsignedEventJson: String,
    ): String =
        when (
            val parsed =
                parseActivityResult(
                    op,
                    resultOk,
                    rejected = readRejectedIntentExtra(data),
                    resultExtra = data?.getStringExtra(Nip55.EXTRA_RESULT),
                    eventExtra =
                        data?.getStringExtra(Nip55.EXTRA_EVENT)
                            ?: aggregateSignedEvent(data, op, unsignedEventJson),
                    packageExtra = data?.getStringExtra(Nip55.EXTRA_PACKAGE),
                )
        ) {
            is ActivityResultOutcome.Value -> {
                trustedSignerPackageFailureReason(
                    data?.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE),
                    expectedPackageName,
                )?.let { reason -> throw MarmotKitException.Runtime(reason) }
                validateSignerPackageEcho(parsed.packageName, expectedPackageName)
                validateSignerValue(op, parsed.value)
            }
            // Not reachable for sign/crypto ops, but keep the branch total.
            is ActivityResultOutcome.PublicKey -> parsed.pubkey
            ActivityResultOutcome.Rejected -> throw MarmotKitException.ExternalSignerRejected()
            is ActivityResultOutcome.Malformed -> throw MarmotKitException.Runtime(parsed.reason)
        }

    private fun validateSignerValue(
        op: SignerOp,
        value: String,
    ): String {
        if (op != SignerOp.SignEvent) return value
        signedEventPubkeyMismatchReason(value, accountPubkey)?.let { reason ->
            throw MarmotKitException.Runtime(reason)
        }
        return value
    }

    companion object {
        const val APPROVAL_TIMEOUT_MS = 120_000L
    }
}

private fun resolveVerifiedSignerPackage(
    appContext: Context,
    accountPubkey: String,
    pendingBinding: PendingSignerBinding?,
): Pair<String, String?>? {
    val activePending = pendingBinding?.takeIf(PendingSignerBinding::isActive)
    return if (activePending != null) {
        val packageName = activePending.packageName
        val pin = activePending.certificatePin
        val verified =
            Nip55.isSignerPackageAvailable(appContext, packageName) &&
                Nip55.verifyExpectedSignerCertificate(appContext, packageName, pin)
        if (verified) packageName to pin else null
    } else {
        val packageName = Nip55.savedSignerPackage(appContext, accountPubkey)
        when {
            packageName == null -> null
            !Nip55.isSignerPackageAvailable(appContext, packageName) -> {
                Nip55.clearSignerPackage(appContext, accountPubkey, packageName)
                null
            }
            // A refusal clears this account's binding inside the check; a stale package leaves a newer one alone.
            !Nip55.verifySignerCertificate(appContext, accountPubkey, packageName) -> null
            else -> packageName to null
        }
    }
}

private fun validateSignerPackageEcho(
    packageName: String?,
    expectedPackageName: String,
) {
    signerPackageEchoMismatchReason(packageName, expectedPackageName)?.let { reason ->
        throw MarmotKitException.Runtime(reason)
    }
}

private fun newRequestId(): String = UUID.randomUUID().toString()

private fun aggregateSignedEvent(
    data: Intent?,
    op: SignerOp,
    unsignedEventJson: String,
): String? {
    if (op != SignerOp.SignEvent || data?.getBooleanExtra(Nip55.EXTRA_AGGREGATE_RESULT, false) != true) {
        return null
    }
    val signature =
        data.getStringExtra(Nip55.EXTRA_SIGNATURE)
            ?: data.getStringExtra(Nip55.EXTRA_RESULT)
    return signedEventFromAggregate(unsignedEventJson, signature)
}
