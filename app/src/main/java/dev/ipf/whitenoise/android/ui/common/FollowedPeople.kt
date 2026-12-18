package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.HowToReg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import java.util.Locale
import java.util.Objects

/**
 * The people the active account follows, as canonical lowercase public-key hex. MDK owns the list; this is the
 * render-time snapshot of its network-free cached read. [None] stands for an unread or unavailable list, so a
 * missing answer never marks anyone as followed.
 */
@Immutable
internal class FollowedPeople(
    private val accountIdsHex: Set<String>,
    /** The account whose list was read; null when no list was read, so the snapshot answers nobody's relationship. */
    private val accountRef: String? = null,
    /** The app's relationship revision when the read started; a later follow change makes the read stale. */
    private val relationshipRevision: Long? = null,
) {
    /** Whether [accountIdHex] is followed; null, npub and non-canonical references are never matched. */
    fun contains(accountIdHex: String?): Boolean = accountIdHex != null && accountIdHex in accountIdsHex

    /** Followed account hex IDs when this snapshot belongs to [accountRef], or null before it has loaded. */
    fun idsForAccount(accountRef: String?): Set<String>? {
        val matchesAccount = accountRef != null && accountRef == this.accountRef
        return if (matchesAccount) accountIdsHex else null
    }

    /**
     * Whether [accountRef] follows [accountIdHex] according to this read, or null when the snapshot holds no list for
     * that account or was read before the follow change that set [relationshipRevision]. Unlike [contains], a read
     * list answers "not followed" too. The revision moves only for follow changes made in this app, so a change synced
     * from another device can leave the answer behind until the next read replaces the list.
     */
    fun followingOrNull(
        accountRef: String?,
        relationshipRevision: Long,
        accountIdHex: String?,
    ): Boolean? {
        val readForAccount = accountRef != null && accountRef == this.accountRef
        if (!readForAccount || relationshipRevision != this.relationshipRevision || accountIdHex == null) return null
        return accountIdHex.lowercase(Locale.ROOT) in accountIdsHex
    }

    /**
     * Equal lists read for the same account and revision compare equal, so a re-read that finds nothing new does not
     * recompose every avatar.
     */
    override fun equals(other: Any?): Boolean {
        if (other !is FollowedPeople) return false
        return other.accountIdsHex == accountIdsHex &&
            other.accountRef == accountRef &&
            other.relationshipRevision == relationshipRevision
    }

    /** Hashes the same fields [equals] compares. */
    override fun hashCode(): Int = Objects.hash(accountIdsHex, accountRef, relationshipRevision)

    companion object {
        val None = FollowedPeople(emptySet())

        /** Keeps the account itself out, so its own avatar never carries the badge. */
        fun of(
            follows: Collection<String>,
            ownAccountIdHex: String?,
            accountRef: String? = null,
            relationshipRevision: Long? = null,
        ): FollowedPeople {
            val ids = follows.toHashSet()
            ownAccountIdHex?.let(ids::remove)
            if (ids.isEmpty() && accountRef == null) return None
            return FollowedPeople(ids, accountRef, relationshipRevision)
        }
    }
}

internal val LocalFollowedPeople = compositionLocalOf { FollowedPeople.None }

/** Whether a row presents its person as followed: its caller already [known] it, or the active account follows them. */
@Composable
internal fun isFollowedPerson(
    known: Boolean,
    accountIdHex: String?,
): Boolean = known || LocalFollowedPeople.current.contains(accountIdHex)

/**
 * Reads the active account's follow list from MDK's local cache whenever the account changes, the app returns to the
 * foreground, this app follows or unfollows someone, or profile data lands. A failed read keeps the same account's
 * last answer. An unavailable first list gets one retry, and another account starts from [FollowedPeople.None].
 */
@Composable
@OptIn(FlowPreview::class)
internal fun rememberFollowedPeople(appState: WhiteNoiseAppState): FollowedPeople {
    val accountRef = appState.activeAccountRef
    val ownAccountIdHex = appState.activeAccount?.accountIdHex
    var followed by remember(accountRef) { mutableStateOf(FollowedPeople.None) }
    var foregroundCount by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { foregroundCount++ }
    // The native runtime is readable only once the app is ready, and a restarted runtime is read afresh.
    val ready = appState.phase == AppPhase.Ready
    LaunchedEffect(accountRef, ownAccountIdHex, ready, appState.runtimeGeneration) {
        if (accountRef == null || !ready) return@LaunchedEffect
        // A follow change or a return to the app reads at once; profile batches land in bursts and are coalesced.
        // Reads run one at a time to completion, and triggers arriving meanwhile fold into the next read.
        merge(
            snapshotFlow { appState.relationshipRevision to foregroundCount },
            snapshotFlow { appState.profileRevisionForCompose.profiles }
                .drop(1)
                .debounce(FOLLOWED_PEOPLE_READ_DEBOUNCE_MILLIS),
        ).conflate().collect {
            val read = readFollowedPeople(appState, accountRef, ownAccountIdHex)
            if (read != null) {
                followed = read
            } else if (followed.idsForAccount(accountRef) == null) {
                delay(FOLLOWED_PEOPLE_READ_DEBOUNCE_MILLIS)
                readFollowedPeople(appState, accountRef, ownAccountIdHex)?.let { followed = it }
            }
        }
    }
    return followed
}

/** Tag each cached read with the relationship revision from its start. */
private suspend fun readFollowedPeople(
    appState: WhiteNoiseAppState,
    accountRef: String,
    ownAccountIdHex: String?,
): FollowedPeople? {
    val revision = appState.relationshipRevision
    val follows =
        try {
            appState.marmotIo { accountFollows(accountRef) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
    return FollowedPeople.of(follows, ownAccountIdHex, accountRef, revision)
}

/**
 * Lays [content], an avatar [avatarSize] across, under the followed-person badge when the active account follows
 * [accountIdHex]. The badge sits outside the avatar's circular clip, so callers that clip their avatar for a ripple
 * wrap that clipped node here rather than passing the account into it.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FollowedPersonAvatarFrame(
    accountIdHex: String?,
    avatarSize: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val followed = LocalFollowedPeople.current.contains(accountIdHex)
    Box(modifier) {
        content()
        if (followed) {
            FollowedPersonBadge(Modifier.align(Alignment.BottomEnd), followedPersonBadgeSize(avatarSize))
        }
    }
}

/** Draws a decorative person-and-check marker with light and dark boundary contrast. */
@Composable
@Suppress("FunctionNaming")
internal fun FollowedPersonBadge(
    modifier: Modifier = Modifier,
    size: Dp = FOLLOWED_PERSON_BADGE_SIZE,
) {
    // At the 48 dp row size the rings are 2 dp and 1 dp; smaller avatars keep the same proportions.
    val outerRing = (size * OUTER_RING_RATIO).coerceAtLeast(1.dp)
    val innerRing = (size * INNER_RING_RATIO).coerceAtLeast(0.5.dp)
    Box(
        modifier =
            modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .padding(outerRing)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurface)
                .padding(innerRing)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .testTag(FOLLOWED_PERSON_BADGE_TEST_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Default.HowToReg,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(size * ICON_RATIO),
        )
    }
}

/** Five twelfths of the avatar (20 dp on a 48 dp row), kept between a legible minimum and a modest maximum. */
internal fun followedPersonBadgeSize(avatarSize: Dp): Dp {
    val proportional = avatarSize * BADGE_TO_AVATAR_RATIO
    return proportional.coerceIn(MIN_BADGE_SIZE, MAX_BADGE_SIZE)
}

internal const val FOLLOWED_PERSON_BADGE_TEST_TAG = "recipient-followed-person-badge"
private val FOLLOWED_PERSON_BADGE_SIZE = 20.dp
private val MIN_BADGE_SIZE = 12.dp
private val MAX_BADGE_SIZE = 28.dp
private const val BADGE_TO_AVATAR_RATIO = 5f / 12f
private const val OUTER_RING_RATIO = 0.1f
private const val INNER_RING_RATIO = 0.05f
private const val ICON_RATIO = 0.65f
private const val FOLLOWED_PEOPLE_READ_DEBOUNCE_MILLIS = 250L
