@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.medialibrary.MediaMonthSection
import dev.ipf.whitenoise.android.ui.medialibrary.MediaTileGrid
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentCategory
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentScaffold
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTile
import dev.ipf.whitenoise.android.ui.medialibrary.SharedPhotoShare
import dev.ipf.whitenoise.android.ui.medialibrary.SharedTileSelectionToggle
import dev.ipf.whitenoise.android.ui.medialibrary.SharedVisualFilter
import dev.ipf.whitenoise.android.ui.medialibrary.backOr
import dev.ipf.whitenoise.android.ui.medialibrary.monthKeyForMedia
import dev.ipf.whitenoise.android.ui.medialibrary.rememberSharedPhotoShare
import dev.ipf.whitenoise.android.ui.medialibrary.selectedTileInset
import dev.ipf.whitenoise.android.ui.medialibrary.selectionBar
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId

/** Mounted group routes use a scripted roster and a gallery with no media source. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class GroupContentMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Observe the selection spring, a quick reversal, inert video, last deselection and both exits. */
    @Test
    fun sharedPhotosReverseSelectionAndRestoreFilters() {
        val scene = SettingsRecording(scenario) { SelectionGallery() }
        val filters = By.res("shared.filter.All")
        val second = By.res("shared.selection.tile.fixture#1")
        scene.record(scenario, "group_photos") {
            startSelection(scene)
            tap("second", second)
            scene.hold(selectedCount(2))
            check(scene.find(second).isChecked)
            tap("try_video", desc(R.string.shared_media_video_not_selectable))
            scene.hold(selectedCount(2))
            val point = scene.find(second).visibleCenter
            mark("remove")
            check(scene.device.click(point.x, point.y))
            SystemClock.sleep(80L)
            mark("restore")
            check(scene.device.click(point.x, point.y))
            scene.hold(selectedCount(2))
            check(scene.find(second).isChecked)
            back("back")
            scene.hold(filters)
            scene.absent(By.res("shared.selection.bar"))
            startSelection(scene)
            tap("last", By.res("shared.selection.tile.fixture#0"))
            scene.hold(filters)
            startSelection(scene)
            tap("close", By.res("shared.selection.close"))
            scene.hold(filters)
            scene.absent(By.res("shared.selection.bar"))
        }
    }

    /** Exercise the real details-to-roster morph and search reveal, then filter and restore the whole roster. */
    @Test
    fun groupMembersSearchAndRoleFilterReturnToOverview() {
        val (state, controller) = roster()
        try {
            val scene =
                SettingsRecording(scenario) {
                    GroupDetailsScreen(state, controller, onBack = { error("Left group details") }, onLeft = {})
                }
            scene.record(scenario, "group_members") {
                val members = By.res("chat_info.all_members")
                val search = desc(R.string.search_members)
                val field = By.res("chat_info.member_search")
                scene.hold(By.res("chat_info.list"))
                if (!scene.device.hasObject(members)) {
                    val bounds = scene.find(By.res("chat_info.list")).visibleBounds
                    val x = bounds.centerX()
                    mark("reveal_members")
                    check(scene.device.swipe(x, bounds.centerY(), x, bounds.top + bounds.height() / 4, 45))
                }
                tap("members", members)
                scene.hold(By.res("chat_info.members_screen"))
                tap("search", search)
                scene.hold(field)
                tap("collapse", search)
                scene.absent(field)
                tap("filter", By.res(MEMBER_LIST_VIEW_BUTTON_TAG))
                tap("admins", text(R.string.member_list_role_admins))
                scene.hold(text(R.string.member_list_sort_name_ascending))
                back("close_menu")
                scene.hold(By.res(memberListViewChipTag(GroupMemberRoleFilter.Admins)))
                tap("clear", By.res(MEMBER_LIST_VIEW_CLEAR_TAG))
                scene.absent(By.res(MEMBER_LIST_VIEW_CHIPS_TAG))
                scene.hold(By.res("chat_info.members_list"))
                back("overview")
                scene.hold(members)
                scene.absent(By.res("chat_info.members_screen"))
            }
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Long press the image and require both the selection count and the checked tile. */
    private fun GroupActions.startSelection(scene: SettingsRecording) {
        val first = By.res("group.artwork.0")
        scene.hold(first)
        val photo = scene.find(first)
        mark("long_press")
        photo.longClick()
        scene.hold(selectedCount(1))
        check(scene.find(By.res("shared.selection.tile.fixture#0")).isChecked)
    }

    /** Match the localized plural as the photo selection changes. */
    private fun selectedCount(count: Int) =
        By.text(
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext.resources
                .getQuantityString(R.plurals.shared_media_photos_selected_count, count, count),
        )

    /** Same offline reader boundary as GroupDetailsScrollTimingDeviceTest. */
    private fun roster(): Pair<WhiteNoiseAppState, ConversationController> {
        val group = conversationTimelineTestGroup()
        val base = conversationTimelineGroupRoster()
        val self = base.members.single()
        val members =
            listOf(self) +
                (1..18).map { index ->
                    self.copy(
                        memberIdHex = index.toString(16).padStart(64, '0'),
                        account = null,
                        local = false,
                        isAdmin = false,
                        isSelf = false,
                        npub = "npub-fixture-$index",
                        displayName = "Member $index",
                    )
                }
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
        val state = conversationTimelineTestAppState(subscriptions)
        val snapshot = members.map { AppGroupMemberRecordFfi(it.memberIdHex, it.account, it.local) }
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group,
                initialMemberSnapshot = GroupMemberSnapshot(snapshot),
                groupRosterReader = { _, _ -> base.copy(members = members, memberCount = members.size.toUInt()) },
            )
        runBlocking { controller.retryMembers() }
        check(controller.memberCount == members.size)
        return state to controller
    }
}

/** Real gallery scaffold, month grid and selection owner. There is no account or attachment source to share. */
@Composable
private fun SelectionGallery() {
    val share =
        rememberSharedPhotoShare(
            ownsShare = { false },
            accountRef = { null },
            currentPhotos = { emptyList() },
            source = { error("No media source") },
            onFailure = { _, error -> throw error },
        )
    val sections =
        remember {
            val tiles = List(6, ::sampleTile)
            listOf(MediaMonthSection(monthKeyForMedia(tiles.first().recordedAt), tiles, ZoneId.systemDefault()))
        }
    SharedContentScaffold(
        category = SharedContentCategory.Media,
        filter = SharedVisualFilter.All,
        onFilter = {},
        onBack = share.backOr { error("Left gallery") },
        loading = false,
        selectionBar = share.selectionBar(loading = false),
    ) {
        MediaTileGrid(sections, rememberLazyGridState(), stringResource(R.string.shared_content_empty)) {
            SampleArt(it, share)
        }
    }
}

/** As in SharedPhotoSelectionScreenshotTest, only the artwork and initial long press are synthetic. */
@Composable
private fun BoxScope.SampleArt(
    tile: SharedMediaTile,
    share: SharedPhotoShare,
) {
    val selecting = share.selection.active
    val selected = share.selection.isSelected(tile)
    val scheme = MaterialTheme.colorScheme
    val colors = listOf(scheme.primary, scheme.secondary, scheme.tertiary)
    val fill = Brush.linearGradient(listOf(colors[tile.attachmentIndex % colors.size], scheme.surfaceVariant))
    val art = Modifier.matchParentSize().selectedTileInset(selected).background(fill)
    if (selecting) {
        Box(art)
        SharedTileSelectionToggle(
            tile = tile,
            selected = selected,
            enabled = !share.sharing,
            description =
                if (tile.isVideo) {
                    stringResource(R.string.shared_media_video_not_selectable)
                } else {
                    stringResource(R.string.shared_media_photo_from, tile.sender)
                },
            onToggle = { share.selection.toggle(tile) },
        )
    } else {
        Box(
            art.testTag("group.artwork.${tile.attachmentIndex}").combinedClickable(
                enabled = !tile.isVideo,
                onClick = {},
                onLongClick = { share.selection.toggle(tile) },
            ),
        )
    }
}

/** Mix a video into the gallery to exercise the unsupported selection path. */
private fun sampleTile(index: Int): SharedMediaTile {
    val video = index == 2
    return SharedMediaTile(
        messageIdHex = "fixture",
        attachmentIndex = index,
        reference =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "11".repeat(32),
                plaintextSha256 = "22".repeat(32),
                nonceHex = "33".repeat(12),
                fileName = if (video) "tile.mp4" else "tile.png",
                mediaType = if (video) "video/mp4" else "image/png",
                version = EncryptedMediaVersionFfi.V2,
                sourceEpoch = 1u,
                dim = null,
                thumbhash = null,
            ),
        mine = false,
        recordedAt = 1_700_049_600uL,
        sender = "Alex",
        isVideo = video,
    )
}
