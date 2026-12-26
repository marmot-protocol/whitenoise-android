package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.AppNetworkRoute
import dev.ipf.whitenoise.android.core.HostSafety
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/** A cancellable, deletion-only host lookup; editable-relay validation retains its existing boundary. */
internal typealias KeyPackageDeletionHostResolver = suspend (String) -> Array<InetAddress>?

/** Result of selecting and using relay sources for one KeyPackage deletion. */
internal sealed interface KeyPackageDeletionResult {
    data object Deleted : KeyPackageDeletionResult

    data object NoUsableRelay : KeyPackageDeletionResult

    data object HostVerificationUnavailable : KeyPackageDeletionResult

    data object Superseded : KeyPackageDeletionResult

    data class Failed(
        val cause: Throwable,
    ) : KeyPackageDeletionResult
}

private sealed interface KeyPackageDeletionRelaySelection {
    data class Ready(
        val relays: List<String>,
    ) : KeyPackageDeletionRelaySelection

    data object NoUsableRelay : KeyPackageDeletionRelaySelection

    data object HostVerificationUnavailable : KeyPackageDeletionRelaySelection

    data object Superseded : KeyPackageDeletionRelaySelection
}

/**
 * Applies the deletion-only relay boundary to MDK-provided source relays.
 *
 * External public WSS endpoints are accepted here because MDK owns their
 * protocol provenance. Its endpoint classifier removes invalid, unsafe, and
 * retired peers one-by-one before Android applies a bounded resolve-time
 * public-address check. DNS can change between this check and the native dial;
 * TLS validation and MDK's literal/localhost checks remain the dial boundary.
 */
internal suspend fun deleteKeyPackageThroughSafeSourceRelays(
    sourceRelays: List<String>,
    classify: suspend (List<String>) -> List<RelayEndpointClassificationFfi>,
    resolve: KeyPackageDeletionHostResolver,
    accountStillActive: () -> Boolean = { true },
    delete: suspend (List<String>) -> Unit,
): KeyPackageDeletionResult =
    Dispatchers.IO.deleteKeyPackageThroughSafeSourceRelays(
        sourceRelays,
        classify,
        resolve,
        accountStillActive,
        delete,
    )

/** Runs the same verification boundary on an explicit dispatcher for deterministic deadline tests. */
internal suspend fun CoroutineDispatcher.deleteKeyPackageThroughSafeSourceRelays(
    sourceRelays: List<String>,
    classify: suspend (List<String>) -> List<RelayEndpointClassificationFfi>,
    resolve: KeyPackageDeletionHostResolver,
    accountStillActive: () -> Boolean = { true },
    delete: suspend (List<String>) -> Unit,
): KeyPackageDeletionResult =
    if (!accountStillActive()) {
        KeyPackageDeletionResult.Superseded
    } else {
        runCatchingCancellable {
            selectKeyPackageDeletionRelays(sourceRelays, classify, resolve, accountStillActive, this)
        }.fold(
            onSuccess = { selection -> executeSelectedKeyPackageDeletion(selection, accountStillActive, delete) },
            onFailure = { failure -> KeyPackageDeletionResult.Failed(failure) },
        ).let { result ->
            // A failure or unusable DNS answer can also finish after an account switch.
            if (accountStillActive()) result else KeyPackageDeletionResult.Superseded
        }
    }

/** Executes only a fully vetted selection and suppresses stale-account presentation. */
private suspend fun executeSelectedKeyPackageDeletion(
    selection: KeyPackageDeletionRelaySelection,
    accountStillActive: () -> Boolean,
    delete: suspend (List<String>) -> Unit,
): KeyPackageDeletionResult =
    when (selection) {
        is KeyPackageDeletionRelaySelection.Ready -> {
            if (!accountStillActive()) {
                KeyPackageDeletionResult.Superseded
            } else {
                runCatchingCancellable {
                    delete(selection.relays)
                    if (accountStillActive()) {
                        KeyPackageDeletionResult.Deleted
                    } else {
                        // The remote acknowledgement cannot be rolled back, but a
                        // superseded account must not receive success UI/reloads.
                        KeyPackageDeletionResult.Superseded
                    }
                }.getOrElse(KeyPackageDeletionResult::Failed)
            }
        }
        KeyPackageDeletionRelaySelection.NoUsableRelay -> KeyPackageDeletionResult.NoUsableRelay
        KeyPackageDeletionRelaySelection.HostVerificationUnavailable ->
            KeyPackageDeletionResult.HostVerificationUnavailable
        KeyPackageDeletionRelaySelection.Superseded -> KeyPackageDeletionResult.Superseded
    }

/** Presents an acknowledged deletion or a current-account recovery result, returning whether to reload. */
internal fun WhiteNoiseAppState.presentKeyPackageDeletionResult(
    result: KeyPackageDeletionResult,
    hostVerificationDetail: AppText,
): Boolean =
    when (result) {
        KeyPackageDeletionResult.Deleted -> {
            presentTransient(R.string.toast_key_package_deleted)
            true
        }
        KeyPackageDeletionResult.NoUsableRelay -> {
            present(
                R.string.toast_couldnt_delete_key_package,
                R.string.error_no_safe_key_package_source_relay,
                copyable = false,
            )
            false
        }
        KeyPackageDeletionResult.HostVerificationUnavailable -> {
            present(R.string.toast_couldnt_delete_key_package, hostVerificationDetail, copyable = false)
            false
        }
        KeyPackageDeletionResult.Superseded -> false
        is KeyPackageDeletionResult.Failed -> {
            presentFailure(R.string.toast_couldnt_delete_key_package, "KEY_PACKAGE_DELETE", result.cause)
            false
        }
    }

/** Classifies bounded protocol sources off-main, then verifies only the approved hosts. */
private suspend fun selectKeyPackageDeletionRelays(
    sourceRelays: List<String>,
    classify: suspend (List<String>) -> List<RelayEndpointClassificationFfi>,
    resolve: KeyPackageDeletionHostResolver,
    accountStillActive: () -> Boolean,
    verificationDispatcher: CoroutineDispatcher,
): KeyPackageDeletionRelaySelection =
    withContext(verificationDispatcher) {
        val candidates = keyPackageDeletionRelayCandidates(sourceRelays)
        when {
            candidates.isEmpty() -> KeyPackageDeletionRelaySelection.NoUsableRelay
            else -> {
                val allowed = classifierAllowedDeletionRelays(classify(candidates))
                when {
                    !accountStillActive() -> KeyPackageDeletionRelaySelection.Superseded
                    allowed.isEmpty() -> KeyPackageDeletionRelaySelection.NoUsableRelay
                    else -> verifyDeletionRelayHosts(allowed, resolve, accountStillActive)
                }
            }
        }
    }

/** Trims and bounds protocol-derived input before it crosses the classifier boundary. */
private fun keyPackageDeletionRelayCandidates(sourceRelays: List<String>): List<String> =
    sourceRelays
        .asSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && it.length <= MAX_KEY_PACKAGE_DELETION_RELAY_CHARS }
        .distinct()
        .take(MAX_KEY_PACKAGE_DELETION_SOURCE_RELAYS)
        .toList()

/** Retains only MDK-approved canonical endpoints, preserving their first-seen order. */
private fun classifierAllowedDeletionRelays(classified: List<RelayEndpointClassificationFfi>): List<String> =
    classified
        .asSequence()
        .filter { it.policy == RelayEndpointPolicyFfi.ALLOWED }
        .mapNotNull(RelayEndpointClassificationFfi::normalizedEndpoint)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .take(MAX_KEY_PACKAGE_DELETION_SOURCE_RELAYS)
        .toList()

/**
 * Resolves one host at a time within one absolute deadline, retaining completed public answers.
 * Only usable outputs consume the native cap: a fast blocked prefix cannot hide a later safe source.
 * A stalled prefix can exhaust the budget; that fails closed without extending the user's wait.
 */
private suspend fun verifyDeletionRelayHosts(
    allowed: List<String>,
    resolve: KeyPackageDeletionHostResolver,
    accountStillActive: () -> Boolean,
): KeyPackageDeletionRelaySelection {
    var verificationUnavailable = false
    val resolveResultByHost = mutableMapOf<String, RelayResolveTimeCheckResult>()
    val usable = mutableListOf<String>()
    val completedWithinDeadline =
        withTimeoutOrNull(KEY_PACKAGE_DELETION_DNS_TOTAL_TIMEOUT_MS) {
            for (relay in allowed) {
                if (usable.size == MAX_KEY_PACKAGE_DELETION_RELAYS || !accountStillActive()) break
                val host = relayHostForDeletionCheck(relay)
                val result =
                    host?.let {
                        resolveResultByHost.getOrPut(it) { relayHostResolveTimeCheckResult(it, resolve) }
                    } ?: RelayResolveTimeCheckResult.Blocked
                when (result) {
                    RelayResolveTimeCheckResult.Passed -> usable += relay
                    RelayResolveTimeCheckResult.Blocked -> Unit
                    RelayResolveTimeCheckResult.Unavailable -> verificationUnavailable = true
                }
            }
            true
        }
    return deletionRelaySelectionAfterVerification(
        usable = usable,
        accountStillActive = accountStillActive(),
        verificationUnavailable = completedWithinDeadline != true || verificationUnavailable,
    )
}

/** Gives account invalidation precedence while preserving vetted answers from a timed-out attempt. */
private fun deletionRelaySelectionAfterVerification(
    usable: List<String>,
    accountStillActive: Boolean,
    verificationUnavailable: Boolean,
): KeyPackageDeletionRelaySelection =
    when {
        !accountStillActive -> KeyPackageDeletionRelaySelection.Superseded
        usable.isNotEmpty() -> KeyPackageDeletionRelaySelection.Ready(usable)
        verificationUnavailable -> KeyPackageDeletionRelaySelection.HostVerificationUnavailable
        else -> KeyPackageDeletionRelaySelection.NoUsableRelay
    }

/** Extracts the classifier-normalized host without imposing Android's editable-relay policy. */
private fun relayHostForDeletionCheck(relay: String): String? =
    runCatching {
        URI(relay)
            .host
            ?.removeSurrounding("[", "]")
            ?.lowercase(Locale.ROOT)
            ?.takeIf(String::isNotBlank)
    }.getOrNull()

/** Bounds each cancellable query; skips local platform DNS whenever a required or fail-closed proxy is active. */
private suspend fun relayHostResolveTimeCheckResult(
    host: String,
    resolve: KeyPackageDeletionHostResolver,
): RelayResolveTimeCheckResult =
    when (val route = AppNetworkPolicy.currentRoute()) {
        is AppNetworkRoute.FailClosed ->
            if (!route.allowsMdkRelayTraffic) {
                RelayResolveTimeCheckResult.Unavailable
            } else if (HostSafety.isPrivateOrLoopbackHost(host)) {
                RelayResolveTimeCheckResult.Blocked
            } else {
                RelayResolveTimeCheckResult.Passed
            }
        is AppNetworkRoute.Socks5 ->
            if (HostSafety.isPrivateOrLoopbackHost(host)) {
                RelayResolveTimeCheckResult.Blocked
            } else {
                RelayResolveTimeCheckResult.Passed
            }
        AppNetworkRoute.Direct -> {
            val resolved = withTimeoutOrNull(KEY_PACKAGE_DELETION_DNS_HOST_TIMEOUT_MS) { resolve(host) }
            when {
                resolved.isNullOrEmpty() -> RelayResolveTimeCheckResult.Unavailable
                resolved.any(HostSafety::isPrivateOrLoopbackAddress) -> RelayResolveTimeCheckResult.Blocked
                else -> RelayResolveTimeCheckResult.Passed
            }
        }
    }

private const val MAX_KEY_PACKAGE_DELETION_RELAYS = 16
private const val MAX_KEY_PACKAGE_DELETION_SOURCE_RELAYS = 256
private const val MAX_KEY_PACKAGE_DELETION_RELAY_CHARS = 2_048
internal const val KEY_PACKAGE_DELETION_DNS_HOST_TIMEOUT_MS = 2_000L
internal const val KEY_PACKAGE_DELETION_DNS_TOTAL_TIMEOUT_MS = 8_000L
