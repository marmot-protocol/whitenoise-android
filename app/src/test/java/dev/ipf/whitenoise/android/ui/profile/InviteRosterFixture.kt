package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayListFfi

/** Model the background roster read after an invite without accepting unrelated calls or another account. */
internal fun emptyInviteRosterReply(
    name: String,
    args: List<Any?>,
    account: String,
    reject: (String) -> Nothing,
): Any {
    when (name) {
        "accountNip65Relays", "accountRelayLists", "refreshProfiles" ->
            if (args.firstOrNull() != account) reject("Unexpected account for $name")
    }
    return when (name) {
        "accountNip65Relays", "cachedIdentityProjections", "refreshProfiles" -> emptyList<Nothing>()
        "accountRelayLists" ->
            AccountRelayListsFfi(
                complete = true,
                missing = emptyList(),
                defaultRelays = emptyList(),
                bootstrapRelays = emptyList(),
                nip65 = RelayListFfi(10_002uL, emptyList()),
                inbox = RelayListFfi(10_050uL, emptyList()),
            )
        "classifyRelayEndpoints" ->
            (args.first() as List<*>).map { relay ->
                RelayEndpointClassificationFfi(relay as String, relay, RelayEndpointPolicyFfi.ALLOWED)
            }
        else -> reject("Unexpected native method $name")
    }
}
