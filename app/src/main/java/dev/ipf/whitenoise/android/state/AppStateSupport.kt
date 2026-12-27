package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import dev.ipf.whitenoise.android.notifications.PushTokenStorageException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/** Default time allowed for cold-start work before the shell becomes actionable. */
internal const val BOOTSTRAP_ACTIONABLE_TIMEOUT_MILLIS = 15_000L

private const val APP_STATE_SCOPE_LOG_TAG = "WhiteNoiseAppState"

internal fun appStateScopeExceptionHandler(
    report: (Throwable) -> Unit = { throwable ->
        if (BuildConfig.DEBUG) {
            Log.w(APP_STATE_SCOPE_LOG_TAG, "unhandled AppState scope failure", throwable)
        } else {
            Log.w(APP_STATE_SCOPE_LOG_TAG, "unhandled AppState scope failure")
        }
    },
): CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable -> report(throwable) }

/** Emits operational detail only from debug builds so release logs remain privacy-bounded. */
internal inline fun appStateDebug(message: () -> String) {
    // Debug-only: these INFO lines are operational/diagnostic and some carry
    // sender/group context, so they must not ship in release logcat. See #39.
    if (BuildConfig.DEBUG) Log.i("DMAppState", message())
}

/** Emits a debug throwable while retaining only a release-safe failure marker in release builds. */
internal inline fun appStateDebug(
    error: Throwable,
    message: () -> String,
) {
    if (BuildConfig.DEBUG) {
        Log.e("DMAppState", message(), error)
    } else {
        Log.e("DMAppState", releaseFailureMarker("APP_STATE", error, message()))
    }
}

/** Deployment environments whose release logs may carry a redacted note beside the failure marker. */
private val VERBOSE_RELEASE_LOG_ENVIRONMENTS = setOf("dev", "preview", "staging")

/** Longest redacted note a release log line carries. */
private const val RELEASE_LOG_NOTE_LIMIT = 200

/**
 * The failure line a release build logs: the operation, the stable error category and the MarmotKit
 * error variant, never exception text. Non-production environments (dev, preview, staging) also carry the
 * caller's note after [redactForReleaseLog], so their logcat can explain a failure without identifiers.
 * The shapes this must never emit are enforced by `scripts/verify-release-runtime.sh`.
 */
internal fun releaseFailureMarker(
    operation: String,
    error: Throwable,
    note: String? = null,
): String =
    buildString {
        append("operation_failed op=").append(operation)
        append(" code=").append(DiagnosticFormatter.errorCode(error))
        DiagnosticFormatter.marmotVariant(error)?.let { append(" mdk=").append(it) }
        if (note != null && BuildConfig.WHITENOISE_DEPLOYMENT_ENVIRONMENT in VERBOSE_RELEASE_LOG_ENVIRONMENTS) {
            append(" note=").append(redactForReleaseLog(note))
        }
    }

private val HEX_IDENTIFIER = Regex("[0-9a-fA-F]{64,}")
private val BECH32_IDENTIFIER = Regex("\\b(npub1|nsec1|nprofile1|note1|nevent1)[0-9a-z]+")
private val URL_OR_PATH = Regex("https?://\\S+|/data/\\S*")
private val FIELD_TOKENS = Regex("\\b(details?|group|message|filename|path|report|error|reason)=")
private val COLLAPSE_WHITESPACE = Regex("\\s+")

/**
 * Strips every identifier and error-text shape release logs must never carry: 64-hex ids, bech32 keys,
 * URLs and data paths, the `field=` tokens the runtime verifier rejects, and exception wording. What
 * remains is operational prose such as which step failed.
 */
internal fun redactForReleaseLog(text: String): String =
    text
        .replace(HEX_IDENTIFIER, "<hex>")
        .replace(BECH32_IDENTIFIER, "<bech32>")
        .replace(URL_OR_PATH, "<url>")
        .replace(FIELD_TOKENS) { "${it.groupValues[1]}:" }
        .replace("Caused by:", "cause:")
        .replace("Exception", "Exc")
        .replace(COLLAPSE_WHITESPACE, " ")
        .trim()
        .take(RELEASE_LOG_NOTE_LIMIT)

/** Waits for one bootstrap attempt without propagating an actionable-shell timeout. */
internal suspend fun awaitBootstrapAttempt(
    attempt: Deferred<Unit>,
    timeoutMillis: Long,
): Boolean =
    withTimeoutOrNull(timeoutMillis) {
        attempt.await()
        true
    } ?: false

/** Returns a trimmed non-empty value or null for absent and blank configuration. */
internal fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/** Builds the account-scoped key used by cached group-member snapshots. */
internal fun groupMemberSnapshotKey(
    accountRef: String?,
    groupIdHex: String,
): String? {
    val account = accountRef?.takeIf { it.isNotBlank() } ?: return null
    return "$account:$groupIdHex"
}

/** Defers passive push work when encrypted state is unavailable without inventing an empty queue. */
internal inline fun <T> observePushState(read: () -> T): T? =
    try {
        read()
    } catch (_: PushTokenStorageException) {
        android.util.Log.w("PushTokenStorage", "lifecycle_work_deferred")
        null
    }

/** Adds host stage attribution after an exception has unwound without retaining its sensitive text. */
internal fun bootstrapFailure(error: Throwable): ErrorPresentation =
    when {
        error is AccountWipeCleanupPending ->
            privacySafeErrorPresentation(
                "ACCOUNT_WIPE_CLEANUP",
                error,
                message = AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete),
                startupDetail = StartupDiagnostics.failureDetail(),
            )
        error.isNetworkPolicyStartupFailure() ->
            privacySafeErrorPresentation(
                "NETWORK_POLICY_UNAVAILABLE",
                error,
                message = AppText.Resource(R.string.network_proxy_startup_failure_message),
                startupDetail = StartupDiagnostics.failureDetail(),
            ).copy(networkPolicyRecovery = true)
        else ->
            privacySafeErrorPresentation("APP_BOOTSTRAP", error, startupDetail = StartupDiagnostics.failureDetail())
    }

/** True when startup failed because the saved installation network policy could not be loaded or applied. */
internal fun Throwable.isNetworkPolicyStartupFailure(): Boolean =
    generateSequence(this) { current -> current.cause?.takeUnless { it === current } }
        .take(NETWORK_POLICY_CAUSE_DEPTH)
        .any { cause ->
            cause is MarmotKitException.NetworkPolicyUnavailable ||
                cause is MarmotKitException.InvalidNetworkPolicy
        }

private const val NETWORK_POLICY_CAUSE_DEPTH = 8
