package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.TtsEngineInfo
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.state.AppReadAloud
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.settingSourceDescription
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Advanced group of a chat's details carries one semantic glyph per row (#2619). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupAdvancedSettingsIconsTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** All six rows show their glyph in the light theme, aligned across switch and chevron rows. */
    @Test fun advancedGroupLight() {
        render()
        capture("group_advanced_icons_light")
    }

    /** AMOLED seams keep the leading column readable at the shared one-pixel row edge. */
    @Test fun advancedGroupAmoledDark() {
        render(darkTheme = true, amoled = true)
        capture("group_advanced_icons_amoled_dark")
    }

    /**
     * Right-to-left at double type: the wrap-text and speech glyphs mirror while the bell and palette
     * keep their orientation, and every leading slot stays aligned as titles wrap.
     */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun advancedGroupRtlLargeFont() {
        render(layoutDirection = LayoutDirection.Rtl, fontScale = 2f)
        capture("group_advanced_icons_rtl_large_font_light")
    }

    /** Each row keeps its own control role, so the glyph changes none of the reported actions. */
    @Test fun rowsKeepTheirControlRoles() {
        render()
        assertRoleCount(Role.Switch, 0)
        assertRoleCount(Role.Button, EXPECTED_BUTTON_ROWS)
    }

    /**
     * The glyphs are decorative. Only the Wide group messages row speaks, once, naming where its value comes from;
     * with nothing set anywhere that is the device level.
     */
    @Test fun decorativeIconsAddNoDescription() {
        render()
        val scopedRow = hasTestTag(SCOPED_ROW_TAG).let { it or hasAnyAncestor(it) }
        val described = SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)

        assertEquals(
            listOf(context.getString(settingSourceDescription(SettingSource.Factory))),
            descriptions(inAdvancedGroup(described and scopedRow)),
        )
        assertEquals(emptyList<String>(), descriptions(inAdvancedGroup(described and !scopedRow)))
    }

    /** Every content description that the merged nodes matching [matcher] expose. */
    private fun descriptions(matcher: SemanticsMatcher): List<String> =
        composeRule
            .onAllNodes(matcher)
            .fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.ContentDescription] }

    /** Counts the merged rows of the Advanced group that report [role]. */
    private fun assertRoleCount(
        role: Role,
        expected: Int,
    ) {
        composeRule
            .onAllNodes(inAdvancedGroup(SemanticsMatcher.expectValue(SemanticsProperties.Role, role)))
            .assertCountEquals(expected)
    }

    /** Restricts [matcher] to the rows of the chat-details Advanced group. */
    private fun inAdvancedGroup(matcher: SemanticsMatcher): SemanticsMatcher {
        val group = hasTestTag(ADVANCED_GROUP_TAG)
        return matcher and hasAnyAncestor(group)
    }

    /** Scrolls the Advanced group into view and records it alone, not the whole viewport. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag(ADVANCED_GROUP_TAG).performScrollTo().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Composes the real details screen for a group whose device has a usable speech engine. */
    private fun render(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val appState = appState()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = GroupMemberSnapshot(listOf(member(SELF_HEX, local = true), member("member-b"))),
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale) {
                    GroupDetailsScreen(
                        appState = appState,
                        controller = controller,
                        onBack = {},
                        onLeft = {},
                        onOpenSearch = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** A state whose resolved speech catalog makes the Read aloud row part of the group. */
    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { SELF_HEX },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
        ).also { it.applyUsableSpeechEngine() }

    /** Publishes a resolved local engine so the conditional Read aloud row composes. */
    private fun WhiteNoiseAppState.applyUsableSpeechEngine() {
        val delegate = AppReadAloud::class.java.getDeclaredField("ttsResolution\$delegate")
        delegate.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val state = delegate.get(readAloud) as androidx.compose.runtime.MutableState<TtsResolutionResult?>
        state.value =
            TtsResolutionResult(
                status = TextToSpeech.SUCCESS,
                engines = listOf(TtsEngineInfo("com.test.tts", "Test TTS", EngineTrust.Local)),
                defaultEnginePackage = "com.test.tts",
                handle = null,
            )
    }

    /** A named group so the section reads Advanced rather than the direct-message actions. */
    private fun group(): AppGroupRecordFfi =
        UiOtherFixtures.groupRecord(GROUP_HEX, "nostr-$GROUP_HEX").copy(
            name = "Weekend hikers",
            admins = listOf(SELF_HEX),
            encryptedMedia = encryptedMedia(),
        )

    /** The media component every group record carries. */
    private fun encryptedMedia(): AppGroupEncryptedMediaComponentFfi {
        val endpoint = AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.example")
        return AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints = listOf(endpoint),
        )
    }

    /** One roster entry; the Advanced group does not depend on member identity. */
    private fun member(
        memberId: String,
        local: Boolean = false,
    ): AppGroupMemberRecordFfi =
        AppGroupMemberRecordFfi(
            memberIdHex = memberId,
            account = if (local) ACCOUNT_REF else null,
            local = local,
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val SELF_HEX = "self-a"
        const val GROUP_HEX = "group-a"
        const val ADVANCED_GROUP_TAG = "chat_info.actions"
        val SCOPED_ROW_TAG = chatSettingRowTag(WIDE_GROUP_MESSAGES)

        /**
         * Sounds & notifications, Chat bubble colors, Wide group messages, Reading & language, and
         * Folders expose five distinct preference links inside Chat settings.
         */
        const val EXPECTED_BUTTON_ROWS = 5
    }
}
