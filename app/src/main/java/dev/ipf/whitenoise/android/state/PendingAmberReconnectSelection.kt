package dev.ipf.whitenoise.android.state

/**
 * In-memory signer selection held for one mounted setup session so returning from Amber's public-key prompt
 * under App Lock = Immediately lets the user unlock and resume directly at proof-of-possession signing (#5126).
 * Never persisted until the challenge signature verifies.
 */
internal class PendingAmberReconnectSelection {
    @Volatile
    private var selected: Selected? = null

    private data class Selected(
        val account: String,
        val signerPackage: String,
        val certificatePin: String,
    )

    fun remember(
        account: String,
        signerPackage: String,
        certificatePin: String,
    ) {
        selected = Selected(account, signerPackage, certificatePin)
    }

    fun matching(
        account: String,
        verifyCertificate: (signerPackage: String, expectedPin: String) -> Boolean,
    ): String? {
        val current = selected?.takeIf { it.account == account } ?: return null
        return if (verifyCertificate(current.signerPackage, current.certificatePin)) {
            current.signerPackage
        } else {
            selected = null
            null
        }
    }

    fun clear() {
        selected = null
    }
}
