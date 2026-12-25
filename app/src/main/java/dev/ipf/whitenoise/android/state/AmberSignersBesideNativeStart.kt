package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * Registers beside native start and returns once every callback has been taken by MDK or failed to register. MDK
 * keeps an accepted callback as soon as it has asked it for its key; the rest of the registration waits for start.
 * A message sent from the chats that open next therefore finds its signer unless registering it failed.
 */
internal suspend fun WhiteNoiseAppState.registerAmberSignersBesideNativeStart(amberAccounts: List<AccountSummaryFfi>) {
    val taken = amberAccounts.associate { it.accountIdHex to CompletableDeferred<Unit>() }
    val registration =
        profileScope.launch { registerAmberSigners(amberAccounts) { taken.getValue(it).complete(Unit) } }
    registration.invokeOnCompletion { taken.values.forEach { it.complete(Unit) } }
    nativeStart.signerRegistration = registration
    taken.values.awaitAll()
}

/** Reports [onKeyRead] when MDK asks for the account's key, the last step before it keeps the callback. */
internal class KeyReadReportingSigner(
    private val signer: ExternalAccountSignerFfi,
    private val onKeyRead: () -> Unit,
) : ExternalAccountSignerFfi by signer {
    override fun publicKey(): String = signer.publicKey().also { onKeyRead() }
}
