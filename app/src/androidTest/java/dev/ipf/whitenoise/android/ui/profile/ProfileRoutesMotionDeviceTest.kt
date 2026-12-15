@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.motionLandmarks
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import dev.ipf.whitenoise.android.ui.settings.SettingsRouteMotion
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real input and the device frame clock drive the profile, its viewer and nested Settings routes. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ProfileRoutesMotionDeviceTest {
    @get:Rule val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** A short pull keeps the viewer open, a long one dismisses it, and nested pages preserve the scroll. */
    @Test
    fun avatarDragAndGroupsReturnToTheScrolledProfile() {
        val scroll = ScrollState(0)
        val scene = SettingsRecording(scenario, amoled = false) { ContactProfile(scroll) }
        val device = scene.device
        val avatar = By.res("person_profile.avatar")
        val viewer = By.desc(PORTRAIT_TITLE)
        val groups = By.res("person_profile.groups_hub")
        val shared = By.res("person_profile.groups")
        scene.hold(avatar)
        val avatarHeight = scene.find(avatar).visibleBounds.height()
        scene.tap(avatar)
        scene.hold(viewer)
        val x = scene.xFromStart(0.7f)
        val height = device.displayHeight
        val y = height / 2
        assertTrue(device.swipe(x, y, x, y + height / 20, DRAG_STEPS))
        scene.hold(viewer)
        assertTrue(device.swipe(x, y, x, y + height / 4, DRAG_STEPS))
        scene.absent(viewer)
        scene.hold(avatar)

        val bottom = height * 3 / 4
        val top = height / 4
        assertTrue(device.swipe(x, bottom, x, top, DRAG_STEPS))
        scene.hold(groups)
        var position = 0
        scenario.scenario.onActivity {
            position = scroll.value
            assertTrue("The profile must scroll past the portrait", position > avatarHeight)
        }
        scene.tap(groups)
        scene.hold(shared)
        scene.tap(shared)
        scene.hold(By.res("groups_in_common.list"))
        scene.hold(By.res("groups_in_common.group.maps"))
        scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
        scene.hold(shared)
        // Back can change Compose routes without the window event UiDevice waits for.
        device.pressBack()
        scene.absent(shared)
        scene.hold(groups)
        scenario.scenario.onActivity { assertEquals(position, scroll.value) }
        assertTrue(device.swipe(x, top, x, bottom, DRAG_STEPS))
        scene.hold(avatar)
        scenario.scenario.onActivity { assertEquals(0, scroll.value) }
    }

    /** The editor receives metadata only after its empty state has been recorded. All pixels are in memory. */
    @Test
    fun delayedProfileOpensPictureMenuAndReturnsToReading() {
        val loaded = CompletableDeferred<UserProfileMetadataFfi>()
        val scene = SettingsRecording(scenario) { RecordingEditor(loaded) }
        val edit = By.res("profile.edit")
        val menu = scene.text(R.string.choose_photos)
        scene.hold(By.res(PROFILE_HERO_LOADING_TAG))
        assertTrue(loaded.complete(profileEditMetadata("Briar", "Morning walks", PORTRAIT_URL, BANNER_URL, "", "")))
        scene.absent(By.res(PROFILE_HERO_LOADING_TAG))
        scene.hold(By.desc(scene.string(R.string.profile_banner)))
        scene.hold(By.desc(scene.string(R.string.profile_view_picture)))
        val avatar = By.res("profile.avatar")
        val width = scene.find(avatar).visibleBounds.width()
        scene.tap(edit)
        scene.hold(By.res("profile.save"))
        assertEquals(width, scene.find(avatar).visibleBounds.width())
        scene.tap(By.res("profile.photo_actions"))
        scene.hold(menu)
        assertTrue(scene.device.pressBack())
        scene.absent(menu)
        scene.hold(By.res("profile.photo_actions"))
        scene.tap(By.res(WHITE_NOISE_TOP_BAR_BACK_TAG))
        scene.hold(edit)
        scene.absent(By.res("profile.save"))
        assertEquals(width, scene.find(avatar).visibleBounds.width())
    }

    private companion object {
        const val DRAG_STEPS = 52
    }
}

private const val PORTRAIT_TITLE = "Briar portrait"
private const val PORTRAIT_URL = "https://profile-motion.invalid/avatar.png"
private const val BANNER_URL = "https://profile-motion.invalid/banner.png"

/** Delay the profile response independently of the cached artwork. */
@Composable
private fun RecordingEditor(loaded: CompletableDeferred<UserProfileMetadataFfi>) {
    val app = rememberMotionProfiles()
    val width = profileBannerTargetWidthPx(LocalConfiguration.current.screenWidthDp.dp)
    LaunchedEffect(width) {
        val pixels = motionLandmarks().asImageBitmap()
        AvatarImageLoader.putCached(PORTRAIT_URL, pixels)
        AvatarImageLoader.putCachedBanner(BANNER_URL, width, pixels)
    }
    ProfileEditScreen(
        appState = app,
        onBack = {},
        cachedProfile = { null },
        loadProfile = { loaded.await() },
        publishProfile = { error("Recording cannot publish") },
        resolveAddress = { null },
        resolveLightning = { false },
    )
}

/** Retain the caller’s scroll position while the profile shows its child pages. */
@Composable
private fun ContactProfile(scroll: ScrollState) {
    val portrait = remember { motionLandmarks().asImageBitmap().also { AvatarImageLoader.putCached(PORTRAIT_URL, it) } }
    val person = remember { recordingContact() }
    val rows = remember { recordingGroups() }
    var page by remember { mutableStateOf(ProfileSheetPage.PROFILE) }
    var viewing by remember { mutableStateOf(false) }
    BackHandler(enabled = page != ProfileSheetPage.PROFILE) {
        page = if (page == ProfileSheetPage.GROUPS_IN_COMMON) ProfileSheetPage.GROUPS_HUB else ProfileSheetPage.PROFILE
    }
    SettingsRouteMotion(
        target = page,
        depth = profileSheetPageDepth(page, ProfileSheetPage.GROUPS_HUB),
        ownerKey = person.seed,
        cardMorph = true,
    ) { target ->
        when (target) {
            ProfileSheetPage.PROFILE ->
                PersonProfileContent(
                    person = person,
                    scroll = scroll,
                    follow = ProfileFollowRowState(enabled = true, inProgress = false, showsUnfollow = false),
                    busy = false,
                    fromGroup = false,
                    copied = false,
                    onBack = {},
                    onMessage = {},
                    onFollow = {},
                    onCopy = {},
                    onAvatar = { viewing = true },
                    onBanner = {},
                    onCopyLightning = {},
                    sharedGroupCount = rows.size,
                    onOpenGroupsHub = { page = ProfileSheetPage.GROUPS_HUB },
                )
            ProfileSheetPage.GROUPS_HUB ->
                RecordingGroupsHub(rows, onOpen = { page = ProfileSheetPage.GROUPS_IN_COMMON }) {
                    page = ProfileSheetPage.PROFILE
                }
            ProfileSheetPage.GROUPS_IN_COMMON ->
                PersonGroupsInCommonContent(
                    rows = rows,
                    unresolved = false,
                    onBack = { page = ProfileSheetPage.GROUPS_HUB },
                    onOpen = {},
                    onAdd = {},
                    onRetry = {},
                )
            else -> error("Unrequested profile route")
        }
    }
    if (viewing) {
        AvatarFullScreenViewer(PORTRAIT_TITLE, person.seed, picture = portrait, onDismiss = { viewing = false })
    }
}

/** Exercise both directions of the shared groups route without leaving the profile. */
@Composable
private fun RecordingGroupsHub(
    rows: List<PersonSharedGroupRow>,
    onOpen: () -> Unit,
    onBack: () -> Unit,
) {
    PersonProfileGroupsHubScreen(
        showSharedGroups = true,
        sharedGroupCount = rows.size,
        canPromote = false,
        busy = false,
        sharedAvatars = { PersonSharedGroupAvatars(rows) },
        onGroupEntry = onOpen,
        onAddToGroup = {},
        onStartGroup = {},
        onStartGroupMeasured = null,
        onPromote = {},
        onBack = onBack,
    )
}

/** Give the groups distinct visible names to track list movement across pages. */
private fun recordingGroups() =
    listOf(
        PersonSharedGroupRow("maps", "Trail maps"),
        PersonSharedGroupRow("plans", "Saturday walks"),
        PersonSharedGroupRow("birds", "Bird sightings"),
    )

/** Keep a single local identity across the profile and shared group pages. */
private fun recordingContact() =
    PersonProfilePresentation(
        title = "Briar",
        publishedName = "Briar",
        seed = "00".repeat(32),
        pictureUrl = PORTRAIT_URL,
        bannerUrl = null,
        avatarClickable = true,
        about =
            "Weekend walks and bird surveys\n\n" +
                "This season's routes\nOak Ridge\nFern Lake\nWest Meadow\nHeron Marsh\nRiver Trail\n" +
                "East Bluff\nThe Dunes\nPine Hollow\nWillow Creek\n" +
                "Vista Point\nThe Headlands\nNorth Crossing\nCedar Valley\n\n" +
                "We meet at the trailhead at sunrise. Bring binoculars, sturdy shoes and a packed lunch.",
        publicKey = BRIAR_KEY,
        nip05 = "briar@example.invalid",
        nip05Verified = false,
        lightningAddress = null,
        hasTarget = true,
        self = false,
    )
