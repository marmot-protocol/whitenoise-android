package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.AppNetworkRoute
import dev.ipf.whitenoise.android.core.HostSafety
import dev.ipf.whitenoise.android.core.MarmotClient
import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.util.Locale

enum class RelayListKind {
    Nip65,
    Inbox,
}

internal enum class RelayUrlValidationResult {
    Acceptable,
    Invalid,
}

/**
 * One relay-list replacement. [readOnlyRelays] are canonical NIP-65 entries MarmotKit keeps read-only,
 * so at least one allowed relay outside them must survive for the account to keep a posting relay.
 * [importedInboxRelays] go to MarmotKit before Android normalizes them, preserving the original authority.
 * [keepExistingInboxRelays] requires every imported address to survive before publishing a recommendation.
 */
internal data class RelayListEditPlan(
    val relays: List<String>,
    val requiredRelays: List<String> = emptyList(),
    val readOnlyRelays: Set<String> = emptySet(),
    val importedInboxRelays: List<String> = emptyList(),
    val keepExistingInboxRelays: Boolean = false,
)

/** The declared addresses one relay edit starts from, with the canonical NIP-65 entries kept read-only. */
internal class RelayEditAddresses(
    val relays: List<String>,
    val readOnly: Set<String> = emptySet(),
)

internal enum class RelayPublishValidationError {
    Invalid,
    Blocked,
    Unavailable,
}

internal sealed interface RelayPublishValidation {
    data class Ready(
        val relays: List<String>,
    ) : RelayPublishValidation

    data class Rejected(
        val error: RelayPublishValidationError,
        val rejectedImports: List<String> = emptyList(),
    ) : RelayPublishValidation
}

/** Canonicalizes secure public relay URLs without restricting them to White Noise-owned hosts. */
internal fun normalizeRelayUrls(
    relays: Iterable<String>,
    allowImportedPorts: Boolean = false,
): List<String> =
    relays
        .mapNotNull { canonicalRelayUrl(it, allowImportedPorts = allowImportedPorts) }
        .distinct()

/** Compares relay URLs independently of explicit default ports and equivalent root paths. */
internal fun canonicalRelayForHealth(url: String): String? =
    canonicalRelayUrl(
        url,
        allowImportedPorts = true,
        forHealth = true,
    )

/** Returns whether a relay URL passes the synchronous structural and literal-host checks. */
internal fun isAcceptableRelayUrl(url: String): Boolean = relayUrlValidationResult(url) == RelayUrlValidationResult.Acceptable

/** Classifies a relay URL for immediate editor feedback; MarmotKit remains the publish boundary. */
internal fun relayUrlValidationResult(url: String): RelayUrlValidationResult =
    if (canonicalRelayUrl(url) == null) RelayUrlValidationResult.Invalid else RelayUrlValidationResult.Acceptable

/** Builds one add mutation, retaining the existing entries and requiring every requested relay. */
internal fun relayListAfterAddition(
    currentRelays: List<String>,
    relaysToAdd: List<String>,
    kind: RelayListKind = RelayListKind.Nip65,
): RelayListEditPlan? {
    val required = relaysToAdd.map { canonicalRelayUrl(it) ?: return null }.distinct()
    if (required.isEmpty()) return null
    return if (kind == RelayListKind.Inbox) {
        RelayListEditPlan(
            relays = required,
            requiredRelays = required,
            importedInboxRelays = currentRelays,
        )
    } else {
        RelayListEditPlan(relays = normalizeRelayUrls(currentRelays + required), requiredRelays = required)
    }
}

/** Builds a removal mutation that deletes only the selected relay and keeps safe imported siblings. */
internal fun relayListAfterRemoval(
    currentRelays: List<String>,
    relayToRemove: String,
    fallbackRelays: List<String> = MarmotClient.bootstrapRelays,
): RelayListEditPlan {
    val target = relayToRemove.trim()
    val remaining =
        currentRelays
            .map(String::trim)
            .filter { it.isNotEmpty() && it != target }
            .distinct()
    val supported = normalizeRelayUrls(remaining)
    return RelayListEditPlan(
        relays = supported.ifEmpty { normalizeRelayUrls(fallbackRelays) },
    )
}

/** Prevents removing the final publishable relay while permitting targeted cleanup. */
internal fun canRemoveRelay(
    currentRelays: List<String>,
    relay: String,
): Boolean = normalizeRelayUrls(currentRelays.filterNot { it.trim() == relay.trim() }).isNotEmpty()

/**
 * Keeps MarmotKit-approved endpoints while requiring all requested additions to survive classification,
 * and refuses a list whose only approved entries are read-only, which would leave no posting relay.
 * A recommendation also fails if it would replace a published Inbox address that cannot be kept.
 */
internal fun validateClassifiedRelayUrls(
    plan: RelayListEditPlan,
    classified: List<RelayEndpointClassificationFfi>,
): RelayPublishValidation {
    val approved =
        classified.mapNotNull { item ->
            if (item.policy != RelayEndpointPolicyFfi.ALLOWED) return@mapNotNull null
            canonicalRelayUrl(
                item.normalizedEndpoint.orEmpty(),
                allowImportedPorts = plan.importedInboxRelays.isNotEmpty(),
            )?.let { item.endpoint to it }
        }
    if (plan.keepExistingInboxRelays) {
        val retained = approved.map { (input, _) -> input }.toSet()
        val rejected = (plan.importedInboxRelays - retained).distinct()
        if (rejected.isNotEmpty()) return RelayPublishValidation.Rejected(RelayPublishValidationError.Blocked, rejected)
    }
    val approvedInputs = approved.mapNotNull { (input, _) -> canonicalRelayUrl(input) }.toSet()
    val allowedRelays = approved.map { (_, relay) -> relay }.distinct()
    return if (approvedInputs.containsAll(plan.requiredRelays) && allowedRelays.any { it !in plan.readOnlyRelays }) {
        RelayPublishValidation.Ready(allowedRelays)
    } else {
        RelayPublishValidation.Rejected(RelayPublishValidationError.Blocked)
    }
}

internal enum class RelayResolveTimeCheckResult {
    Passed,
    Blocked,
    Unavailable,
}

/** Injectable DNS resolver for relay resolve-time SSRF checks (unit tests). */
internal typealias RelayHostResolver = (String) -> Array<InetAddress>?

/**
 * Resolve-time SSRF guard for app-owned relay fetches. Call from a background
 * dispatcher after cheap [canonicalRelayUrl] / [normalizeRelayUrls] canonicalization.
 */
internal fun relayUrlResolveTimeCheckResult(
    canonicalUrl: String,
    resolve: RelayHostResolver = ::resolveRelayHost,
): RelayResolveTimeCheckResult {
    val host =
        runCatching { URI(canonicalUrl).host?.removeSurrounding("[", "]") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    return if (host == null) {
        RelayResolveTimeCheckResult.Blocked
    } else {
        // Under a required proxy (or verified authenticated MDK proxy), never leak relay hostnames to local DNS;
        // MDK owns proxy-side relay resolution and safety checks. Fail closed as Unavailable when unreadable.
        when (val route = AppNetworkPolicy.currentRoute()) {
            AppNetworkRoute.Direct -> checkDirectRelayHost(host, resolve)
            is AppNetworkRoute.Socks5 -> RelayResolveTimeCheckResult.Passed
            is AppNetworkRoute.FailClosed ->
                if (route.allowsMdkRelayTraffic) {
                    RelayResolveTimeCheckResult.Passed
                } else {
                    RelayResolveTimeCheckResult.Unavailable
                }
        }
    }
}

private fun checkDirectRelayHost(
    host: String,
    resolve: RelayHostResolver,
): RelayResolveTimeCheckResult {
    val resolved = resolve(host)
    return when {
        resolved.isNullOrEmpty() -> RelayResolveTimeCheckResult.Unavailable
        resolved.none { HostSafety.isPrivateOrLoopbackAddress(it) } -> RelayResolveTimeCheckResult.Passed
        else -> RelayResolveTimeCheckResult.Blocked
    }
}

internal fun relayUrlPassesResolveTimeCheck(
    canonicalUrl: String,
    resolve: RelayHostResolver = ::resolveRelayHost,
): Boolean = relayUrlResolveTimeCheckResult(canonicalUrl, resolve) == RelayResolveTimeCheckResult.Passed

/** Resolve-checks only newly requested relays; removal plans preserve unreachable imported relays. */
internal fun requiredRelaysResolveTimeCheckResult(
    plan: RelayListEditPlan,
    resolve: RelayHostResolver = ::resolveRelayHost,
): RelayResolveTimeCheckResult {
    for (relay in plan.requiredRelays) {
        val result = relayUrlResolveTimeCheckResult(relay, resolve)
        if (result != RelayResolveTimeCheckResult.Passed) return result
    }
    return RelayResolveTimeCheckResult.Passed
}

private fun resolveRelayHost(host: String): Array<InetAddress>? = runCatching { InetAddress.getAllByName(host) }.getOrNull()

private const val MAX_TCP_PORT = 65535

/** Allows the default secure port, plus other valid ports on previously published Inbox addresses. */
private fun Int.isRelayPortAllowed(allowImportedPorts: Boolean): Boolean =
    when (this) {
        -1, 443 -> true
        else -> allowImportedPorts && this in 1..MAX_TCP_PORT
    }

/** Canonicalizes a structurally safe URL. Custom ports are limited to native-normalized imported Inbox entries. */
private fun canonicalRelayUrl(
    url: String,
    allowImportedPorts: Boolean = false,
    forHealth: Boolean = false,
): String? {
    return runCatching {
        val uri = URI(url.trim())
        if (uri.scheme?.equals("wss", ignoreCase = true) != true || uri.userInfo != null) {
            return@runCatching null
        }
        val (host, declaredPort) = uri.relayHostAndPort() ?: return@runCatching null
        if (!declaredPort.isRelayPortAllowed(allowImportedPorts)) return@runCatching null
        val canonicalHost = host.lowercase(Locale.ROOT)
        // SSRF guard: relay URLs can arrive from untrusted protocol messages, so
        // never accept one that points the client at loopback or the local
        // network. See issue #82.
        if (HostSafety.isPrivateOrLoopbackHost(canonicalHost)) return@runCatching null
        val authorityHost = if (canonicalHost.contains(":")) "[$canonicalHost]" else canonicalHost
        val port =
            declaredPort
                .takeIf { it >= 0 && !(forHealth && it == 443) }
                ?.let { ":$it" }
                .orEmpty()
        val path = if (forHealth && uri.rawPath == "/") "" else uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        "wss://$authorityHost$port$path$query"
    }.getOrNull()
}

/** Java URI puts Unicode hosts and their ports in the raw authority instead of its host and port fields. */
private fun URI.relayHostAndPort(): Pair<String, Int>? {
    host?.let { return it.removeSurrounding("[", "]") to port }
    return rawAuthority?.takeUnless { '@' in it }?.let { authority ->
        val hostname = IDN.toASCII(authority.substringBefore(':'))
        val portText = authority.substringAfter(':', "")
        when {
            hostname.isBlank() -> null
            portText.isEmpty() -> hostname to -1
            portText.all { it in '0'..'9' } -> portText.toIntOrNull()?.let { hostname to it }
            else -> null
        }
    }
}
