package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.maintenanceAccountRefs
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeopleSource
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import kotlinx.coroutines.CancellationException

/** Reads [accountRef]'s follow availability through the app's MDK runtime, off the main thread. */
internal class AppStateFollowAvailabilityReader(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String,
    private val runtime: MarmotInterface,
    private val expectedAccountId: String? = null,
) : FollowAvailabilityReader {
    private val nativeRef = expectedAccountId ?: accountRef

    /** Pages the native cache using the capture bound to this reader. */
    override suspend fun page(
        after: String?,
        limit: UInt,
    ): FollowAvailabilityPageFfi = io { followAvailabilityPage(nativeRef, after, limit) }

    /** Looks up the same account's native operation ID for progress and cancellation. */
    override suspend fun status(): FollowAvailabilityRefreshStatusFfi = io { followAvailabilityStatus(nativeRef) }

    /** Checks signed-in eligibility and runtime identity again before admitting network work. */
    override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi {
        val accounts =
            checkNotNull(appState.authoritativeAccounts.value) { "Follow availability account list is unavailable" }
        val account = accounts.firstOrNull { it.label == accountRef && it.accountIdHex == expectedAccountId }
        check(account != null && !account.unlinked && accountRef in appState.maintenanceAccountRefs(listOf(account))) {
            "Follow availability account is unavailable"
        }
        return io { refreshFollowAvailability(nativeRef) }
    }

    /** Cancels only the captured operation on this account's runtime, including during sign-out. */
    override suspend fun cancel(operationId: ULong): Boolean = io { cancelFollowAvailability(nativeRef, operationId) }

    /** Runs one binding call on the runtime's IO dispatcher, never on the main thread. */
    private suspend fun <T> io(call: suspend MarmotInterface.() -> T): T =
        appState.marmotIo {
            if (this !== runtime) throw CancellationException("Follow availability runtime was replaced")
            call()
        }
}

/**
 * Attaches the New message screen to its account's check. Cached rows are reread when the runtime is ready and
 * follows change. The app owns any running check and its updates to the account's readiness badges.
 */
@Composable
internal fun rememberFriendsOnMarmot(
    appState: WhiteNoiseAppState,
    accountRef: String?,
): FriendsOnMarmotDiscovery? {
    accountRef ?: return null
    val authoritativeAccounts by appState.authoritativeAccounts.collectAsState()
    if (authoritativeAccounts == null) return null
    val discovery = appState.friendsOnMarmot.forAccount(accountRef) ?: return null
    val ready = appState.phase == AppPhase.Ready
    val follows = LocalFollowedPeople.current
    LaunchedEffect(discovery, ready, appState.relationshipRevision, follows) { if (ready) discovery.load() }
    return discovery
}

/** The New message row: shown while the account follows anyone, with the last known ready count once read. */
@Immutable
internal data class FriendsOnMarmotEntry(
    val readyCount: Int?,
)

/**
 * The New message row for [discovery], or null without an account or while it follows nobody.
 * Seeds the ready badge count from its account's warm [LocalReadyPeopleSource] for the current relationship revision
 * so an older [discovery] snapshot cannot mask a newer warm count.
 */
@Composable
internal fun friendsOnMarmotEntry(discovery: FriendsOnMarmotDiscovery?): FriendsOnMarmotEntry? {
    discovery ?: return null
    val state by discovery.state.collectAsState()
    val readyPeople = discovery.readyPeople
    val currentRevision = readyPeople?.currentRevision
    val stateCurrent = state.loaded && (currentRevision == null || state.loadedRevision == currentRevision)
    val readyCount =
        when {
            readyPeople?.isWarmForCurrentRevision() == true -> readyPeople.people.size
            stateCurrent -> state.readyIds.size
            readyPeople?.hasPublished == true -> readyPeople.people.size
            state.loaded -> state.readyIds.size
            else -> 0
        }
    val followsSomeone =
        if (state.loaded) state.total > 0 else LocalFollowedPeople.current != FollowedPeople.None
    return if (followsSomeone) FriendsOnMarmotEntry(readyCount.takeIf { it > 0 }) else null
}

/** The People you follow row of the New message action group. */
@Composable
internal fun FriendsOnMarmotEntryLink(
    context: SettingsRowContext,
    entry: FriendsOnMarmotEntry,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val count = entry.readyCount
    SettingsLink(
        context,
        stringResource(R.string.friends_on_marmot_title),
        onClick,
        modifier = Modifier.testTag("new_message.friends"),
        subtitle =
            if (count != null) {
                pluralStringResource(R.plurals.friends_on_marmot_entry_ready_count, count, count)
            } else {
                stringResource(R.string.friends_on_marmot_entry_subtitle)
            },
        enabled = enabled,
        leading = { SettingsLeadingIcon(R.drawable.ic_how_to_reg) },
    )
}
