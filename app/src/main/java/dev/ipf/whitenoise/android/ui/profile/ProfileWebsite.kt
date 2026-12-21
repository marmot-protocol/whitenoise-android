package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.WebLinkConfirmation
import dev.ipf.whitenoise.android.ui.openMarkdownLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PROFILE_WEBSITE_TAG = "person_profile.website"

/**
 * A validated profile destination shared by accessibility, confirmation and browser launch.
 * [authority] is the complete scheme, ASCII host and port shown in the compact row.
 */
@Immutable
internal data class ProfileWebsite(
    val destination: String,
    val authority: String,
)

/** A website read for one person, so a value read for one target never shows or opens for another. */
internal data class ShownProfileWebsite(
    val targetHex: String,
    val website: ProfileWebsite,
)

/** One user-initiated confirmation request with its own identity across repeated taps of the same URL. */
internal data class PendingProfileWebsite(
    val id: Long,
    val shown: ShownProfileWebsite,
)

/**
 * Transient website state for one open Profile sheet. It keeps only what is on screen and the confirmation in
 * progress; MDK stays the owner of the stored value, and the sheet drops this holder when it closes or locks.
 */
@Stable
internal class ProfileWebsiteSession {
    /** Advances each time this sheet's relay refresh finishes, so the cached website is read again. */
    var refreshes by mutableIntStateOf(0)
        private set
    private var nextPendingId = 0L
    private var shown by mutableStateOf<ShownProfileWebsite?>(null)
    private var pending by mutableStateOf<PendingProfileWebsite?>(null)

    /** Records that the sheet's one relay refresh returned, whether or not it changed the profile. */
    fun refreshCompleted() {
        refreshes++
    }

    /** The website to show for [targetHex], or null when none was read for that person. */
    fun websiteFor(targetHex: String?): ProfileWebsite? = shown?.takeIf { it.targetHex == targetHex }?.website

    /** Shows a completed read. A changed or missing value withdraws a confirmation started for the old one. */
    fun publish(
        targetHex: String,
        website: ProfileWebsite?,
    ) {
        val next = website?.let { ShownProfileWebsite(targetHex, it) }
        if (pending?.shown != next) pending = null
        shown = next
    }

    /** Asks to confirm opening the website shown for [targetHex]; nothing opens until the confirmation does. */
    fun requestOpen(
        targetHex: String?,
        canAct: Boolean,
    ) {
        val current = shown?.takeIf { canAct && it.targetHex == targetHex } ?: return
        pending = PendingProfileWebsite(++nextPendingId, current)
    }

    /** The website awaiting confirmation for [targetHex], while it is still the one shown. */
    fun pendingFor(targetHex: String?): PendingProfileWebsite? =
        pending?.takeIf {
            it.shown.targetHex == targetHex && it.shown == shown
        }

    /** Drops all display and consent state when the root page stops being eligible. */
    fun clear() {
        shown = null
        pending = null
    }

    /** Withdraws only this request, leaving a replacement confirmation intact. */
    fun dismissPending(request: PendingProfileWebsite) {
        if (pending == request) pending = null
    }

    /**
     * Consumes the pending confirmation at most once and returns the destination to open, or null when the sheet
     * can no longer act, the person changed, the shown website changed or the value no longer passes the policy.
     */
    fun consumeConfirmed(
        request: PendingProfileWebsite,
        targetHex: String?,
        canAct: Boolean,
    ): String? {
        if (pending != request) return null
        pending = null
        val target = request.shown
        if (!canAct || target.targetHex != targetHex || target != shown) return null
        return sanitizeProfileWebsite(target.website.destination)?.takeIf { it == target.website }?.destination
    }
}

/** Reads [accountIdHex]'s cached website from MDK off the main thread, pinned to the current profile-cache lifetime. */
internal suspend fun WhiteNoiseAppState.readProfileWebsite(accountIdHex: String): ProfileWebsite? {
    val account = activeAccountRef ?: return null
    val runtime = runtimeGeneration
    return readPinnedProfileWebsite(profileCacheLifetime) { isCurrent ->
        marmotIo {
            if (isCurrent() && activeAccountRef == account && runtimeGeneration == runtime) {
                userProfileWebsite(accountIdHex)
            } else {
                null
            }
        }.takeIf { activeAccountRef == account && runtimeGeneration == runtime }
    }
}

/**
 * The website row of the root Profile page, with its local read and its open confirmation.
 *
 * One effect reads the viewed person's cached website when the target resolves, when the sheet's relay refresh
 * finishes, when that person's profile revision changes and when the app returns to the foreground. It runs only
 * while this page is composed, which excludes profile subpages, the lock screen and a closed sheet. Leaving the page
 * withdraws a pending confirmation, and opening rechecks the owner and the website inside the confirm callback.
 */
@Suppress("FunctionNaming")
@Composable
internal fun PersonProfileWebsite(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    session: ProfileWebsiteSession,
    targetHex: String?,
    visible: Boolean,
) {
    if (!visible) return
    val revision = targetHex?.let { appState.profileAccountRevisionForCompose(it) }
    ProfileWebsiteContent(
        session = session,
        targetHex = targetHex,
        revision = revision,
        canAct = { owner.canAct() && !appState.appLock.screenVisible },
        readWebsite = { appState.readProfileWebsite(it) },
    )
}

/** Loads only while STARTED, drops state on page exit, and rechecks eligibility after the dialog closes. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileWebsiteContent(
    session: ProfileWebsiteSession,
    targetHex: String?,
    revision: Any?,
    canAct: () -> Boolean,
    readWebsite: suspend (String) -> ProfileWebsite?,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val started = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val currentCanAct by rememberUpdatedState(canAct)
    val currentReader by rememberUpdatedState(readWebsite)
    val eligible = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && currentCanAct() }
    val active = started && canAct()
    var foregroundEpoch by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle, session) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) session.clear()
                if (event == Lifecycle.Event.ON_START) foregroundEpoch++
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(session, targetHex, active) { onDispose(session::clear) }
    // Adding the observer replays START for an already active host; skip the pre-replay effect.
    val readEpoch = foregroundEpoch
    LaunchedEffect(session, targetHex, session.refreshes, revision, active, foregroundEpoch) {
        if (targetHex == null || !eligible() || readEpoch != foregroundEpoch) return@LaunchedEffect
        val website = currentReader(targetHex)
        currentCoroutineContext().ensureActive()
        if (eligible() && readEpoch == foregroundEpoch) session.publish(targetHex, website)
    }
    if (!active) return
    session.websiteFor(targetHex)?.let { website ->
        ProfileWebsiteRow(website, onOpen = { session.requestOpen(targetHex, eligible()) })
    }
    val context = LocalContext.current
    session.pendingFor(targetHex)?.let { request ->
        key(request.id) {
            WebLinkConfirmation(
                url = request.shown.website.destination,
                onDismiss = { session.dismissPending(request) },
                onConfirm = {
                    session.consumeConfirmed(request, targetHex, eligible())?.let { openMarkdownLink(context, it) }
                },
                showWholeDestination = true,
            )
        }
    }
}

/**
 * One centered row naming the website and its complete authority. Tapping it asks for confirmation; it never opens the
 * browser itself. The destination stays left to right inside a right-to-left layout.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileWebsiteRow(
    website: ProfileWebsite,
    onOpen: () -> Unit,
) {
    val description = stringResource(R.string.profile_website_display, website.destination)
    Row(
        modifier =
            Modifier
                .semantics(mergeDescendants = true) { contentDescription = description }
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.profile_open_website),
                    onClick = onOpen,
                ).padding(horizontal = WhiteNoiseSpacing.Related)
                .testTag(PROFILE_WEBSITE_TAG),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.profile_website_display, "\u2066${website.authority}\u2069"),
            modifier = Modifier.weight(1f, fill = false),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
        )
        Icon(
            painterResource(R.drawable.ic_open_in_new),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
