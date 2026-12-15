package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.whitenoise.android.core.HostSafety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.Locale

/**
 * Why a relay address shown in settings needs attention, for presentation and add-sheet feedback.
 *
 * MarmotKit remains the dial and publish boundary: its `classifyRelayEndpoints` reports every onion endpoint as
 * `UNSAFE`, the same value it uses for plaintext clearnet and private hosts, so it cannot tell these apart yet
 * (mdk#2588). This split chooses wording, and it never admits an address MarmotKit would refuse.
 */
internal enum class RelayAddressAttention {
    /** A secure public `wss://` address the editor accepts. */
    None,

    /** An ordinary clearnet host over unencrypted `ws://`. */
    InsecureTransport,

    /** An onion-service host, reachable only through Tor, which White Noise does not route through. */
    OnionRequiresTor,

    /** Malformed, unsupported or unsafe: an address White Noise can't use, whatever the reason. */
    Unusable,
}

/**
 * Classifies by the parsed scheme and host, never by substrings: `.onion` inside a path, query, username or a
 * suffix such as `.onion.example` does not make an address an onion relay.
 *
 * Stopgap: the onion branch mirrors MDK's own TorRequired rule — the parsed domain, trailing dot trimmed, ends in
 * `.onion` — because MarmotKit folds that reason into `UNSAFE`. It applies to `ws://` too, as MDK onboarding keeps
 * both schemes as Tor declarations. Delete it and read the reason from MarmotKit once mdk#2588 exposes it.
 */
internal fun relayAddressAttention(url: String): RelayAddressAttention {
    val trimmed = url.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull()
    val scheme = uri?.scheme?.lowercase(Locale.ROOT)
    val host =
        uri
            ?.takeIf { it.userInfo == null && scheme in RELAY_SCHEMES }
            ?.host
            ?.lowercase(Locale.ROOT)
            ?.trimEnd('.')
            ?.takeIf { it.isNotEmpty() }
    return when {
        host != null && isOnionHost(host) -> RelayAddressAttention.OnionRequiresTor
        relayUrlValidationResult(trimmed) == RelayUrlValidationResult.Acceptable -> RelayAddressAttention.None
        scheme == "ws" && host != null && !HostSafety.isPrivateOrLoopbackHost(host) ->
            RelayAddressAttention.InsecureTransport
        else -> RelayAddressAttention.Unusable
    }
}

/** MDK's onion rule (`ends_with(".onion")` on the dot-trimmed domain); a bare `onion` host is not one. */
internal fun isOnionHost(host: String): Boolean = host.lowercase(Locale.ROOT).trimEnd('.').endsWith(ONION_SUFFIX)

private val RELAY_SCHEMES = setOf("ws", "wss")
private const val ONION_SUFFIX = ".onion"

internal data class QuarantinedGroupRow(
    val groupId: String,
    val reason: AppGroupHydrationQuarantineReasonFfi,
)

internal interface QuarantinedGroupsAccess {
    fun isCurrent(): Boolean

    suspend fun load(): List<QuarantinedGroupRow>

    suspend fun retry(groupId: String): Boolean
}

/** A signed-in signing account not being signed out or wiped. Snapshot-backed; recheck before each native call. */
internal fun WhiteNoiseAppState.signedInAccountEligible(account: String? = activeAccountRef): Boolean =
    !signOutInProgress &&
        !wipeInProgress &&
        accounts.any { it.label == account && it.isSignedInSigningAccount() }

/** Captures the account and native runtime; MDK owns recovery and concurrent native calls. */
internal fun WhiteNoiseAppState.quarantinedGroupsAccess(): QuarantinedGroupsAccess? {
    val account = activeAccountRef ?: return null
    val runtime = captureHostPerformanceRuntimeOwner()?.runtime
    val generation = runtimeGeneration
    return if (runtime == null || !developerMode || !signedInAccountEligible(account)) {
        null
    } else {
        NativeQuarantinedGroupsAccess(account, runtime, {
            activeAccountRef == account &&
                runtimeGeneration == generation &&
                developerMode &&
                signedInAccountEligible(account)
        })
    }
}

internal class NativeQuarantinedGroupsAccess(
    private val account: String,
    private val runtime: AppMarmotRuntime,
    private val owns: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : QuarantinedGroupsAccess {
    override fun isCurrent(): Boolean = owns()

    override suspend fun load(): List<QuarantinedGroupRow> =
        withContext(dispatcher) {
            requireCurrent()
            runtime.marmot.quarantinedGroups(account).map { QuarantinedGroupRow(it.groupIdHex, it.reason) }
        }

    override suspend fun retry(groupId: String): Boolean =
        withContext(dispatcher) {
            requireCurrent()
            // An admitted native recovery can finish after the screen is retired. Its result
            // belongs to MDK; the controller publishes it only while its captured owner is current.
            withContext(NonCancellable) { runtime.marmot.retryHydrateQuarantinedGroup(account, groupId) }
        }

    private fun requireCurrent() {
        if (!isCurrent()) throw CancellationException("Quarantine screen owner retired")
    }
}
