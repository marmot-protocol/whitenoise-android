package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.AutoFetchHostPolicyFfi
import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.RuntimeNetworkClassFfi

/** Script the split policy and lease calls separately, returning the effective grant on publication. */
internal class NativeFetchPolicyFixture {
    var policy =
        AutomaticFetchPolicyFfi(
            AutoFetchNetworkRuleFfi.ALWAYS,
            AutoFetchNetworkRuleFfi.UNMETERED_ONLY,
            AutoFetchNetworkRuleFfi.ALWAYS,
            AutoFetchNetworkRuleFfi.NEVER,
            AutoFetchNetworkRuleFfi.ALWAYS,
            AutoFetchSenderAudienceFfi.ALL_MEMBERS,
            AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY,
        )

    /** The four Android admission flags that a published online lease enables. */
    fun applied(network: Any?): AttachmentAutomaticPermissionFfi {
        fun permits(rule: AutoFetchNetworkRuleFfi): Boolean =
            when (network) {
                RuntimeNetworkClassFfi.UNMETERED -> rule != AutoFetchNetworkRuleFfi.NEVER
                RuntimeNetworkClassFfi.METERED -> rule == AutoFetchNetworkRuleFfi.ALWAYS
                else -> false
            }
        return AttachmentAutomaticPermissionFfi(
            permits(policy.images),
            permits(policy.videos),
            permits(policy.audio),
            permits(policy.files),
        )
    }
}
