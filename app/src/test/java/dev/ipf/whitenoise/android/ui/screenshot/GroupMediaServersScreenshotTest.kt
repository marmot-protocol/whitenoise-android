package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.ui.group.BLOSSOM_LOCATOR_KIND_V1
import dev.ipf.whitenoise.android.ui.group.GroupMediaServerDraft
import dev.ipf.whitenoise.android.ui.group.GroupMediaServerEditorState
import dev.ipf.whitenoise.android.ui.group.GroupMediaServersScreen
import dev.ipf.whitenoise.android.ui.group.MediaServerAddError
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for Group media servers across member, dark error, RTL large-font draft, and confirm states. */
@Config(qualifiers = "en-w360dp-h900dp-mdpi")
class GroupMediaServersScreenshotTest : ShotsComposeTest() {
    /** Read-only member view in light theme with two servers and the admin-control callout. */
    @Test
    fun memberLight() {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = false) {
                GroupMediaServersScreen(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    endpoints = DEFAULT_ENDPOINTS,
                    mediaEnabled = true,
                    rosterState = GroupRosterLoadState.READY,
                    hasEditRights = false,
                    mutationsBlocked = false,
                    saving = false,
                    defaultServers = DEFAULTS,
                    onSave = { _, _ -> },
                    onBack = {},
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_media_servers_member_light.png")
    }

    /** Admin editor in dark theme showing an inline https validation error. */
    @Test
    fun adminEditorDark() {
        val state =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft = GroupMediaServerDraft.fromEndpoints(DEFAULT_ENDPOINTS),
                initialPendingUrl = "http://blossom.example",
                initialInlineError = MediaServerAddError.NonHttps,
            )
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true) {
                GroupMediaServersScreen(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    endpoints = DEFAULT_ENDPOINTS,
                    mediaEnabled = true,
                    rosterState = GroupRosterLoadState.READY,
                    hasEditRights = true,
                    mutationsBlocked = false,
                    saving = false,
                    defaultServers = DEFAULTS,
                    onSave = { _, _ -> },
                    onBack = {},
                    editorState = state,
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_media_servers_admin_editor_dark.png")
    }

    /** Admin draft in RTL at 200% font scale showing remove buttons and Use default servers. */
    @Test
    @Config(qualifiers = "en-w360dp-h1160dp-mdpi")
    fun adminDraftRtlLarge() {
        val customDraft =
            GroupMediaServerDraft.fromEndpoints(
                listOf(
                    blossom("https://media.example.org:8443/blossom/"),
                    blossom("https://blossom.ditto.pub"),
                ),
            )
        val state =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft = customDraft,
            )
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = false,
                fontScale = 2f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                GroupMediaServersScreen(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    endpoints = DEFAULT_ENDPOINTS,
                    mediaEnabled = true,
                    rosterState = GroupRosterLoadState.READY,
                    hasEditRights = true,
                    mutationsBlocked = false,
                    saving = false,
                    defaultServers = DEFAULTS,
                    onSave = { _, _ -> },
                    onBack = {},
                    editorState = state,
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_media_servers_admin_draft_rtl_large.png")
    }

    /** Save confirmation dialog in light theme listing Added and Removed servers. */
    @Test
    fun confirmLight() {
        val updatedDraft =
            GroupMediaServerDraft.fromEndpoints(
                listOf(
                    blossom("https://blossom.divine.video"),
                    blossom("https://media.example.org"),
                ),
            )
        val state =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft = updatedDraft,
                initialConfirmOpen = true,
            )
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = false) {
                GroupMediaServersScreen(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    endpoints = DEFAULT_ENDPOINTS,
                    mediaEnabled = true,
                    rosterState = GroupRosterLoadState.READY,
                    hasEditRights = true,
                    mutationsBlocked = false,
                    saving = false,
                    defaultServers = DEFAULTS,
                    onSave = { _, _ -> },
                    onBack = {},
                    editorState = state,
                )
            }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_media_servers_confirm_light.png")
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val GROUP = "group-media-servers-shot"
        val DEFAULTS = listOf("https://blossom.divine.video", "https://blossom.ditto.pub")
        val DEFAULT_ENDPOINTS = DEFAULTS.map(::blossom)

        /** Creates a `blossom-v1` FFI endpoint fixture. */
        fun blossom(url: String) = AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, url)
    }
}
