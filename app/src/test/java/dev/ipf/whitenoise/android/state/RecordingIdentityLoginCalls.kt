package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi

/** A plain nsec sign-in the surface asked the engine for. */
internal data class LoginCall(
    val nsec: String,
    val relays: List<String>,
    val keyPackageRelays: List<String>,
    val selectedRelaysOnly: Boolean = false,
)

/** A consent-gated setup recovery the surface asked the engine for. */
internal data class RecoveryCall(
    val nsec: String,
    val relays: List<String>,
    val keyPackageRelays: List<String>,
    val acknowledged: Boolean,
    val selectedRelaysOnly: Boolean = false,
)

/** Counts which login binding a sign-in reaches; both fail by default since activation has no JVM stand-in. */
internal class RecordingIdentityLoginCalls(
    private val loginFails: suspend () -> Throwable,
    private val beginFails: (suspend () -> Throwable)? = null,
    private val recoveryFails: suspend () -> Throwable = { MarmotKitException.Runtime("recovery failed") },
) : IdentityLoginCalls {
    val setupBegins = mutableListOf<String>()

    /** The selected-relays-only choice each identity-only attempt carried, in order. */
    val setupBeginSelections = mutableListOf<Boolean>()
    val logins = mutableListOf<LoginCall>()
    val recoveries = mutableListOf<RecoveryCall>()

    /** Records identity-only attempts, allowing tests to distinguish preflight failure from legacy fallback. */
    override suspend fun beginOnboarding(
        nsec: String,
        selectedRelaysOnly: Boolean,
    ): OnboardingSnapshotFfi? {
        setupBegins += nsec
        setupBeginSelections += selectedRelaysOnly
        beginFails?.let { throw it() }
        return null
    }

    /** Records fallback to the legacy login boundary. */
    override suspend fun login(
        nsec: String,
        relays: List<String>,
        keyPackageRelays: List<String>,
        selectedRelaysOnly: Boolean,
    ): AccountSummaryFfi {
        logins += LoginCall(nsec, relays, keyPackageRelays, selectedRelaysOnly)
        throw loginFails()
    }

    /** Records each explicit recovery acknowledgment so callers can assert that preflight cannot imply consent. */
    override suspend fun loginRecoveringIncompleteSetup(
        nsec: String,
        relays: List<String>,
        keyPackageRelays: List<String>,
        acknowledgePossibleKeyPackageOrphan: Boolean,
        selectedRelaysOnly: Boolean,
    ): AccountSummaryFfi {
        recoveries +=
            RecoveryCall(nsec, relays, keyPackageRelays, acknowledgePossibleKeyPackageOrphan, selectedRelaysOnly)
        throw recoveryFails()
    }
}

/** Signed-out app state for the JVM sign-in tests: no platform services, engine logins recorded. */
internal fun signInTestAppState(
    context: Context,
    engine: IdentityLoginCalls,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(StateBNoDrafts),
        accountIdHexResolver = { null },
        accounts = emptyList(),
        activeAccountRef = "",
        identityLoginCalls = engine,
    )
