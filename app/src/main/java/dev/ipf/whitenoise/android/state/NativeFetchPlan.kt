package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RuntimeNetworkClassFfi

/** One snapshot drives both Android's admission checks and MDK's network lease. */
internal data class NativeFetchPlan(
    val permission: AttachmentAutomaticPermissionFfi,
    val network: RuntimeNetworkClassFfi,
) {
    /**
     * Android's roaming and transport choices are finer than MDK's two online network classes.
     * Mirror the effective category mask while the lease is revoked. A later change revokes it
     * before recomputing. Keep the native sender, server and avatar rules, even while offline.
     */
    suspend fun prepare(
        engine: MarmotInterface,
        account: String,
    ) {
        if (network != RuntimeNetworkClassFfi.UNMETERED && network != RuntimeNetworkClassFfi.METERED) return
        val stored = engine.automaticFetchPolicy(account)
        val effective = categories(stored)
        if (effective != stored) engine.setAutomaticFetchPolicy(account, effective)
    }

    /** Map only the four categories governed by Android's media settings. */
    internal fun categories(stored: AutomaticFetchPolicyFfi): AutomaticFetchPolicyFfi =
        stored.copy(
            images = rule(permission.images),
            videos = rule(permission.videos),
            audio = rule(permission.audio),
            files = rule(permission.files),
        )

    /** Restrictions are already folded into the category decision for this network. */
    private fun rule(allowed: Boolean): AutoFetchNetworkRuleFfi {
        if (allowed) return AutoFetchNetworkRuleFfi.ALWAYS
        return AutoFetchNetworkRuleFfi.NEVER
    }
}

/**
 * Report the validated transport to MDK. An app pause stops the four attachment categories only.
 * Visible avatars still use the native avatar policy, including any system network restriction.
 */
internal fun AttachmentPermissionNetworkSnapshot.fetchPlan(
    matrix: MediaAutoDownloadMatrix,
    paused: Boolean,
): NativeFetchPlan {
    val network =
        when {
            systemSaverRestricted -> RuntimeNetworkClassFfi.RESTRICTED
            !hasValidatedInternet -> RuntimeNetworkClassFfi.OFFLINE
            networkTypes.isEmpty() -> RuntimeNetworkClassFfi.UNKNOWN
            MediaAutoDownloadNetwork.Metered in networkTypes -> RuntimeNetworkClassFfi.METERED
            else -> RuntimeNetworkClassFfi.UNMETERED
        }
    return NativeFetchPlan(
        matrix.nativePermission(networkTypes, hasValidatedInternet, paused, systemSaverRestricted),
        network,
    )
}
