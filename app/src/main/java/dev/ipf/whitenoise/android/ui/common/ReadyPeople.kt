package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.AppStateFollowAvailabilityReader
import dev.ipf.whitenoise.android.ui.chats.newchat.pageAll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate

/**
 * The active account's follows that MDK reports READY for Marmot messaging, as canonical lowercase public-key hex.
 * MDK owns the availability rows; this is a render-time snapshot of its network-free page read. [None] stands for an
 * unread list, so a missing or failed read never marks anyone ready. Not ready is not shown either: a follow outside
 * the set may be unchecked, expired or unreachable.
 */
@Immutable
internal class ReadyPeople(
    private val accountIdsHex: Set<String>,
) {
    /** Number of ready follows in this snapshot. */
    val size: Int get() = accountIdsHex.size

    /** Whether [accountIdHex] is a ready follow; null and non-canonical references are never matched. */
    fun contains(accountIdHex: String?): Boolean = accountIdHex != null && accountIdHex in accountIdsHex

    /** This snapshot without the people [keep] rejects. */
    fun retaining(keep: (String) -> Boolean): ReadyPeople {
        val ids = accountIdsHex.filterTo(HashSet(), keep)
        return when (ids.size) {
            accountIdsHex.size -> this
            0 -> None
            else -> ReadyPeople(ids)
        }
    }

    override fun equals(other: Any?): Boolean = other is ReadyPeople && other.accountIdsHex == accountIdsHex

    override fun hashCode(): Int = accountIdsHex.hashCode()

    companion object {
        val None = ReadyPeople(emptySet())

        /** Keeps the account itself out, so its own rows never claim it is ready to chat with itself. */
        fun of(
            readyIds: Collection<String>,
            ownAccountIdHex: String?,
        ): ReadyPeople {
            val ids = readyIds.toHashSet()
            ownAccountIdHex?.let(ids::remove)
            return if (ids.isEmpty()) None else ReadyPeople(ids)
        }
    }
}

/**
 * One account's [ReadyPeople]. Every reader of that account's availability rows, the app-wide read and the People you
 * follow check, takes a ticket with [startRead] before its native read and hands the answer to [publish], so a read
 * that started earlier never replaces a later one, and a read that started before a follow change made in this app is
 * dropped; every such change starts a fresh read. Each source belongs to one signed-in account in the current
 * runtime, so an account switch attaches to the other account's source. Main thread only.
 */
@Stable
internal class ReadyPeopleSource(
    val accountRef: String,
    private val ownAccountIdHex: String?,
    /** The app's relationship revision, which moves when this app follows or unfollows someone. */
    private val relationshipRevision: () -> Long = { 0L },
) {
    var people: ReadyPeople by mutableStateOf(ReadyPeople.None)
        private set
    private var appliedRevision by mutableStateOf<Long?>(null)
    private var issued = 0L
    private var applied = 0L

    /** Current relationship revision observed by this source. */
    val currentRevision: Long get() = relationshipRevision()

    /** Whether at least one availability read has published to [people]. */
    val hasPublished: Boolean get() = appliedRevision != null

    /** Whether [people] already holds a published read for the current [relationshipRevision]. */
    fun isWarmForCurrentRevision(): Boolean = appliedRevision == relationshipRevision()

    /** One read's place in start order and the relationship revision it started under. */
    class Ticket(
        val order: Long,
        val revision: Long,
    )

    /** The ticket for a read about to start. */
    fun startRead(): Ticket = Ticket(++issued, relationshipRevision())

    /** Applies the ready ids from the read with [ticket] unless a later-started read answered or a follow changed. */
    fun publish(
        ticket: Ticket,
        readyIds: Collection<String>,
    ) {
        if (ticket.order <= applied || ticket.revision != relationshipRevision()) return
        applied = ticket.order
        appliedRevision = ticket.revision
        people = ReadyPeople.of(readyIds, ownAccountIdHex)
    }

    /**
     * Keeps the last answer after a failed read but drops anyone [follows], read at the current relationship revision,
     * shows this account no longer follows, so an unfollowed person never keeps the label until the next good read.
     */
    fun dropUnfollowed(follows: FollowedPeople) {
        val revision = relationshipRevision()
        people = people.retaining { follows.followingOrNull(accountRef, revision, it) != false }
    }
}

internal val LocalReadyPeople = compositionLocalOf { ReadyPeople.None }

/** The active account's source, so the People you follow check can publish what it reads; null without an account. */
internal val LocalReadyPeopleSource = staticCompositionLocalOf<ReadyPeopleSource?> { null }

/**
 * Supplies [LocalFollowedPeople], [LocalReadyPeople], [LocalReadyPeopleSource], [LocalKnownAgentAccounts],
 * [LocalMyAgents] and [LocalMyAgentMarks], and the [LocalPeoplePictures] that every screen starts from with the
 * [LocalFollowsNow] it asks.
 */
@Composable
internal fun peopleRelationshipsFor(appState: WhiteNoiseAppState): Array<ProvidedValue<*>> {
    val followed = rememberFollowedPeople(appState)
    val source = rememberReadyPeopleSource(appState, followed)
    val knownAgents = rememberKnownAgentAccounts(appState)
    val myAgents = rememberMyAgents(appState)
    val myAgentMarks = rememberMyAgentMarks(appState)
    val follows = rememberFollowsNow(followed)
    val pictures = rememberPeoplePictures(appState, follows)
    return arrayOf(
        LocalFollowedPeople provides followed,
        LocalReadyPeopleSource provides source,
        LocalReadyPeople provides (source?.people ?: ReadyPeople.None),
        LocalKnownAgentAccounts provides knownAgents,
        LocalMyAgents provides myAgents,
        LocalMyAgentMarks provides myAgentMarks,
        LocalFollowsNow provides follows,
        LocalPeoplePictures provides pictures,
        LocalPicturePermission provides pictures,
    )
}

/**
 * Reads the active account's ready follows from MDK's cached availability rows, network-free, whenever the account
 * or runtime changes, the app returns to the foreground, this app follows or unfollows someone, or a reread of the
 * account's [follows] finds a different list. A failed read keeps that account's last answer for the people it
 * still follows. Each account attaches to its own app-owned source.
 */
@Composable
@Suppress("TooGenericExceptionCaught") // A failed read keeps the last answer rather than clearing it.
internal fun rememberReadyPeopleSource(
    appState: WhiteNoiseAppState,
    follows: FollowedPeople,
): ReadyPeopleSource? {
    val accountRef = appState.activeAccountRef
    val accounts by appState.authoritativeAccounts.collectAsState()
    val source = accountRef?.takeIf { accounts != null }?.let { appState.friendsOnMarmot.forAccount(it)?.readyPeople }
    val currentFollows by rememberUpdatedState(follows)
    var foregroundCount by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { foregroundCount++ }
    val ready = appState.phase == AppPhase.Ready
    LaunchedEffect(source, ready, appState.runtimeGeneration) {
        if (source == null || !ready) return@LaunchedEffect
        val runtime = appState.marmotOrNull() ?: return@LaunchedEffect
        val reader = AppStateFollowAvailabilityReader(appState, source.accountRef, runtime)
        // Reads run one at a time; triggers arriving meanwhile fold into the next read.
        snapshotFlow { Triple(appState.relationshipRevision, foregroundCount, currentFollows) }.conflate().collect {
            val ticket = source.startRead()
            val readyIds =
                try {
                    reader.pageAll().filter { it.state == FollowAvailabilityStateFfi.READY }.map { it.accountIdHex }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    source.dropUnfollowed(currentFollows)
                    return@collect
                }
            source.publish(ticket, readyIds)
        }
    }
    return source
}

/**
 * The messaging-readiness indicator: MDK holds a current key package for this follow, so a chat can start now. It is a
 * glyph with Ready to chat as its content description, separate from the followed badge.
 */
@Composable
internal fun ReadyToChatIcon(
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Icon(
        painterResource(R.drawable.ic_chat),
        contentDescription = stringResource(R.string.friends_on_marmot_ready_label),
        modifier = modifier.size(size).testTag(READY_TO_CHAT_TEST_TAG),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Adds the readiness icon beside [name]. Centered profile names keep a small slot on each side so a long name wraps
 * identically when readiness changes, and the icon stays aligned with the first line.
 */
@Composable
internal fun NameWithReadyToChat(
    ready: Boolean,
    nameStyle: TextStyle,
    modifier: Modifier = Modifier,
    centered: Boolean = false,
    name: @Composable (Modifier) -> Unit,
) {
    if (!ready && !centered) {
        name(modifier)
        return
    }
    val size = if (centered) PROFILE_READY_ICON_SIZE else with(LocalDensity.current) { nameStyle.fontSize.toDp() }
    val topInset = with(LocalDensity.current) { ((nameStyle.lineHeight.toDp() - size) / 2).coerceAtLeast(0.dp) }
    Row(
        modifier = if (centered) modifier.semantics(mergeDescendants = true) {} else modifier,
        horizontalArrangement =
            Arrangement.spacedBy(
                Dimens.spaceXs,
                if (centered) Alignment.CenterHorizontally else Alignment.Start,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (centered) Spacer(Modifier.size(size))
        name(Modifier.weight(1f, fill = false))
        if (ready) {
            val icon = if (centered) Modifier.align(Alignment.Top).padding(top = topInset) else Modifier
            ReadyToChatIcon(size, icon)
        } else {
            Spacer(Modifier.size(size))
        }
    }
}

internal const val READY_TO_CHAT_TEST_TAG = "ready-to-chat"

private val PROFILE_READY_ICON_SIZE = 16.dp
