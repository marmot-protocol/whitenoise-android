package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ConnectivityBannerState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.rules.ExternalResource
import org.robolectric.Shadows.shadowOf

/** Resets process-wide avatar image caches and fetchers around each screenshot test. */
class AvatarLoaderResetRule : ExternalResource() {
    override fun before() = reset()

    override fun after() = reset()

    private fun reset() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }
}

/** Standard theme matrix used across feature screenshot suites. */
internal enum class FeatureShotTheme(
    val slug: String,
    val darkTheme: Boolean,
    val amoled: Boolean,
    val rtl: Boolean,
    val fontScale: Float,
) {
    LIGHT("light", darkTheme = false, amoled = false, rtl = false, fontScale = 1f),
    DARK("dark", darkTheme = true, amoled = false, rtl = false, fontScale = 1f),
    AMOLED("amoled", darkTheme = true, amoled = true, rtl = false, fontScale = 1f),
    LARGE_RTL("large_rtl", darkTheme = true, amoled = false, rtl = true, fontScale = 2f),
}

/**
 * Sets [content] inside [ShotsTheme] when [rtl] is explicitly specified, or directly inside
 * [WhiteNoiseTheme] when [rtl] is null so configuration-driven RTL qualifiers stay intact.
 */
internal fun ComposeContentTestRule.setFeatureShotContent(
    darkTheme: Boolean = false,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    rtl: Boolean? = null,
    content: @Composable () -> Unit,
) = setContent {
    if (rtl != null) {
        ShotsTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, rtl = rtl, content = content)
    } else {
        WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, content = content)
    }
}

/** Sets [content] inside a themed [Surface] using either the theme's default surface or background color. */
@Suppress("LongParameterList")
internal fun ComposeContentTestRule.setFeatureShotSurface(
    darkTheme: Boolean = false,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    rtl: Boolean? = null,
    modifier: Modifier = Modifier,
    useBackgroundColor: Boolean = false,
    content: @Composable () -> Unit,
) = setFeatureShotContent(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, rtl = rtl) {
    if (useBackgroundColor) {
        Surface(modifier = modifier, color = MaterialTheme.colorScheme.background, content = content)
    } else {
        Surface(modifier = modifier, content = content)
    }
}

/** Sets [content] inside [ShotsScaledTheme] for density-scaled screenshot suites. */
internal fun ComposeContentTestRule.setFeatureScaledContent(
    darkTheme: Boolean = false,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    rtl: Boolean = false,
    content: @Composable () -> Unit,
) = setContent {
    ShotsScaledTheme(
        darkTheme = darkTheme,
        amoled = amoled,
        fontScale = fontScale,
        layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        content = content,
    )
}

/**
 * Pumps the Robolectric main looper while waiting for [condition]. With `mainClock.autoAdvance` on, each check advances
 * one frame, so an animation needs a set number of checks however long each one takes; the default bound is a hang
 * guard for a busy CI fork, not a performance assertion.
 */
internal fun ComposeContentTestRule.waitUntilIdleLooper(
    timeoutMillis: Long = 30_000L,
    condition: () -> Boolean,
) = waitUntil(timeoutMillis = timeoutMillis) {
    shadowOf(Looper.getMainLooper()).idle()
    condition()
}

/** Minimal [UserProfileMetadataFfi] with neutral nulls for fields a screenshot test does not exercise. */
@Suppress("LongParameterList")
internal fun featureUserProfile(
    displayName: String? = null,
    name: String? = displayName?.lowercase(),
    picture: String? = null,
    about: String? = null,
    nip05: String? = null,
    lud16: String? = null,
) = UserProfileMetadataFfi(
    name = name,
    displayName = displayName,
    about = about,
    picture = picture,
    nip05 = nip05,
    lud16 = lud16,
)

/** Healthy or customized [GroupRecoveryStatusFfi] for conversation recovery and timeline screenshot tests. */
@Suppress("LongParameterList")
internal fun featureRecoveryStatus(
    groupIdHex: String = "group",
    automaticRecoveryFailed: Boolean = false,
    pendingReinvites: UInt = 0u,
    failedReinvites: UInt = 0u,
    rejoinInvitations: List<GroupRejoinInvitationFfi> = emptyList(),
    historyMayBeIncomplete: Boolean = false,
    historyNoticeIds: List<String> = emptyList(),
) = GroupRecoveryStatusFfi(
    groupIdHex = groupIdHex,
    automaticRecoveryFailed = automaticRecoveryFailed,
    pendingReinvites = pendingReinvites,
    failedReinvites = failedReinvites,
    rejoinInvitations = rejoinInvitations,
    historyMayBeIncomplete = historyMayBeIncomplete,
    historyNoticeIds = historyNoticeIds,
)

/** Single-account [WhiteNoiseAppState] seeded for first-frame chat-list screenshot tests. */
@Suppress("LongParameterList")
internal fun firstFrameAppState(
    accountRef: String,
    accountIdHex: String,
    profileReader: suspend (String) -> UserProfileMetadataFfi? = { null },
    profileDisplayNameReader: suspend (String) -> String? = { null },
) = WhiteNoiseAppState(
    context = ApplicationProvider.getApplicationContext<Context>(),
    draftStore = DraftStore(ShotsFixtures.NoDrafts),
    accountIdHexResolver = { accountIdHex },
    accounts = listOf(ShotsFixtures.account(accountRef, accountIdHex)),
    activeAccountRef = accountRef,
    profileReader = profileReader,
    profileDisplayNameReader = profileDisplayNameReader,
    profileRefreshRequest = {},
)

/** Unnamed legacy group without media endpoints, used by first-frame chat-row screenshot tests. */
internal fun firstFrameDirectGroup(
    groupIdHex: String,
    nostrGroupIdHex: String = groupIdHex,
) = ShotsFixtures.group(
    groupIdHex = groupIdHex,
    name = "",
    admins = emptyList(),
    nostrGroupIdHex = nostrGroupIdHex,
    encryptedMedia = ShotsFixtures.encryptedMedia(null),
)

/** Idle [ChatListTopBar] with no-op callbacks for screenshot fixtures. */
@Composable
internal fun FeatureChatListTopBar(
    appState: WhiteNoiseAppState,
    searchFocusRequester: FocusRequester = remember { FocusRequester() },
    connectivityState: ConnectivityBannerState = ConnectivityBannerState.Hidden,
) = ChatListTopBar(
    appState = appState,
    searchOpen = false,
    searchQuery = "",
    searchFocusRequester = searchFocusRequester,
    onSearchQueryChange = {},
    onSearchOpen = {},
    onSearchClose = {},
    onMic = {},
    onOpenSettings = {},
    onSwitchAccount = {},
    connectivityState = connectivityState,
)
