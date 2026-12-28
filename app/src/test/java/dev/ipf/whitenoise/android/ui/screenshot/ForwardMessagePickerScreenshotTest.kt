package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessagePickerContent
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardStartFailure
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ForwardMessagePickerScreenshotTest : ShotsComposeV2Test() {
    /** A refused selection offers recovery in the picker at the largest text scale. */
    @Test
    @Config(fontScale = 2f)
    fun privateKeyRefusalAtLargeFont() {
        val (appState, _) = pickerFixture(FolderFixture.NONE, rtl = false)
        val originGroup = "ff".repeat(32)
        val payload = ForwardMessagePayload.Text(originGroup, "aa".repeat(32), "Synthetic key nsec1" + "q".repeat(58))
        var dismissed = false
        composeRule.setContent {
            ShotsTheme(darkTheme = true) {
                Surface {
                    ForwardMessageSheet(
                        appState = appState,
                        payloads = listOf(payload),
                        sourceAccountRef = ACCOUNT_REF,
                        originGroupIdHex = originGroup,
                        onDismiss = { dismissed = true },
                        verifySubmit = { true },
                    )
                }
            }
        }
        val failure =
            composeRule.onNodeWithText(
                appState.appContext.getString(R.string.forward_private_key_blocked),
                useUnmergedTree = true,
            )
        val forward = composeRule.onNodeWithTag("forward.confirm")
        val recipient = composeRule.onNodeWithText("Person 1")
        recipient.performSemanticsAction(SemanticsActions.OnClick) { click -> assertTrue(click()) }
        recipient.assertIsSelected()
        forward.assertIsEnabled()
        assertNull(appState.forwarding.state.value)
        assertFalse(dismissed)
        failure.assertDoesNotExist()
        val titleLayout = composeRule.onNodeWithTag("forward.title", useUnmergedTree = true).textLayout()
        assertEquals(2f, titleLayout.layoutInput.density.fontScale, 0f)

        forward.performClick()

        failure
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val noticeLayout = failure.textLayout()
        assertEquals(2f, noticeLayout.layoutInput.density.fontScale, 0f)
        assertFalse("The refusal must fit in the dialog at 200%", noticeLayout.hasVisualOverflow)
        recipient.assertIsSelected()
        forward.assertIsEnabled()
        assertNull(appState.forwarding.state.value)
        assertFalse(dismissed)
    }

    /**
     * Pictures the selected and the refused picker at the largest text scale. The content renders without its dialog,
     * because the dialog measures full-screen content one pixel too tall at first and, under Robolectric, sometimes
     * never measures it again.
     */
    @Test
    @Config(fontScale = 2f)
    fun privateKeyRefusalPicturesAtLargeFont() {
        val (appState, groupIds) = pickerFixture(FolderFixture.NONE, rtl = false)
        var startFailure by mutableStateOf<Int?>(null)
        composeRule.setContent {
            ShotsTheme(darkTheme = true) {
                Surface {
                    CompositionLocalProvider(LocalForwardStartFailure provides startFailure) {
                        ForwardMessagePickerContent(
                            appState = appState,
                            messageCount = 1,
                            attachmentCount = 0,
                            originGroupIdHex = "ff".repeat(32),
                            sourceAccountRef = ACCOUNT_REF,
                            onDismiss = {},
                            onForward = { _, _ -> false },
                            initialSelectedGroupIds = listOf(groupIds.first()),
                        )
                    }
                }
            }
        }
        val picker = composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG)
        val refusal = appState.appContext.getString(R.string.forward_private_key_blocked)
        composeRule.onNodeWithText("Person 1").assertIsSelected()
        composeRule.onNodeWithText(refusal).assertDoesNotExist()
        picker.captureRoboImage("src/test/snapshots/forward_message_picker_large_selected.png")

        composeRule.runOnIdle { startFailure = R.string.forward_private_key_blocked }

        composeRule.onNodeWithText(refusal).assertIsDisplayed()
        composeRule.onNodeWithText("Person 1").assertIsSelected()
        picker.captureRoboImage("src/test/snapshots/forward_message_picker_private_key_blocked.png")
    }

    /** Reads the text actually laid out by the dialog window. */
    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    /** The no-folder picker keeps its existing destination-first dark presentation. */
    @Test fun multiMessageMediaPickerDark() =
        renderPicker(
            fontScale = 1f,
            layoutDirection = LayoutDirection.Ltr,
            snapshotPath = "src/test/snapshots/forward_message_picker_dark.png",
            folderFixture = FolderFixture.NONE,
        )

    /** A mixed-selection folder remains compact beside enlarged destination text. */
    @Test fun multiMessageMediaPickerLargeFont() =
        renderPicker(
            fontScale = 1.6f,
            layoutDirection = LayoutDirection.Ltr,
            snapshotPath = null,
            darkTheme = false,
            folderFixture = FolderFixture.ONE,
        )

    /** Narrow RTL with enlarged Arabic folder labels keeps destination rows reachable below one chip region. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h700dp-mdpi")
    fun multiMessageMediaPickerRtl() {
        renderPicker(
            fontScale = 1.6f,
            layoutDirection = LayoutDirection.Rtl,
            snapshotPath = "src/test/snapshots/forward_message_picker_rtl.png",
            filteredSnapshotPath = "src/test/snapshots/forward_message_picker_rtl_filtered.png",
            folderFixture = FolderFixture.MANY,
        )
    }

    /** Light appearance uses the shared chat-list chip language for the single-folder case. */
    @Test fun oneFolderPickerLight() =
        renderPicker(
            fontScale = 1f,
            layoutDirection = LayoutDirection.Ltr,
            snapshotPath = "src/test/snapshots/forward_message_picker_folder_light.png",
            filteredSnapshotPath = "src/test/snapshots/forward_message_picker_folder_light_filtered.png",
            darkTheme = false,
            folderFixture = FolderFixture.ONE,
        )

    /** Many long labels stay in a bounded horizontal control region on AMOLED. */
    @Test fun manyLongFoldersPickerAmoled() =
        renderPicker(
            fontScale = 1f,
            layoutDirection = LayoutDirection.Ltr,
            snapshotPath = "src/test/snapshots/forward_message_picker_folders_amoled.png",
            filteredSnapshotPath = "src/test/snapshots/forward_message_picker_folders_amoled_filtered.png",
            darkTheme = true,
            amoled = true,
            folderFixture = FolderFixture.MANY,
        )

    /** Landscape preserves destination scrolling at the maximum text scale with both folder control rows. */
    @Test
    @Config(sdk = [36], qualifiers = "w780dp-h360dp-land-mdpi")
    fun landscapeLargeFont() {
        renderPicker(
            2f,
            LayoutDirection.Ltr,
            null,
            darkTheme = false,
            folderFixture = FolderFixture.ONE,
            landscape = true,
        )
    }

    /**
     * Captures the production picker (when [snapshotPath] is set) and, after selecting the last folder, its filtered
     * list (when [filteredSnapshotPath] is set), then proves destinations remain reachable.
     */
    @Suppress("LongParameterList") // Theme, direction, scale, fixture and capture vary per case.
    private fun renderPicker(
        fontScale: Float,
        layoutDirection: LayoutDirection,
        snapshotPath: String?,
        filteredSnapshotPath: String? = null,
        darkTheme: Boolean = true,
        amoled: Boolean = false,
        folderFixture: FolderFixture,
        landscape: Boolean = false,
    ) {
        val (appState, groupIds) = pickerFixture(folderFixture, layoutDirection == LayoutDirection.Rtl)
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                amoled = amoled,
                fontScale = fontScale,
                layoutDirection = layoutDirection,
            ) {
                Surface {
                    ForwardMessagePickerContent(
                        appState = appState,
                        messageCount = 11,
                        attachmentCount = 11,
                        originGroupIdHex = "ff".repeat(32),
                        sourceAccountRef = ACCOUNT_REF,
                        onDismiss = {},
                        onForward = { _, _ -> true },
                        initialSelectedGroupIds = folderFixture.initialSelection(groupIds),
                    )
                }
            }
        }
        if (snapshotPath != null) {
            composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG).captureRoboImage(snapshotPath)
        }
        composeRule.onNodeWithTag("destination.filter.all").assertIsDisplayed()
        val region = composeRule.onNodeWithTag("destination.filters").getUnclippedBoundsInRoot()
        assertTrue("folder controls must remain one bounded row", (region.bottom - region.top).value <= 80f)
        if (folderFixture != FolderFixture.NONE) {
            val folder = appState.chatFolderPreferences.foldersFor(ACCOUNT_REF).last()
            val filterTag = "destination.filter.${folder.id}"
            composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(filterTag))
            composeRule.onNodeWithTag(filterTag).performClick()
            if (landscape) {
                composeRule.onNodeWithTag("forward.destinations").performScrollToNode(hasText("Person 1"))
            }
            if (filteredSnapshotPath != null) {
                composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG).captureRoboImage(filteredSnapshotPath)
            }
            composeRule.onNodeWithTag("destination.filter.all").performClick()
        }
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToNode(hasText("Person 8"))
        composeRule.onNodeWithText("Person 8").assertIsDisplayed()
        appState.chatFolderPreferences.clearAllForAccount(ACCOUNT_REF)
    }

    /** Creates the real picker state and local folder fixtures before composition begins. */
    private fun pickerFixture(
        folderFixture: FolderFixture,
        rtl: Boolean,
    ): Pair<WhiteNoiseAppState, List<String>> {
        val chats = (0 until 8).map { index -> hexId(0x20 + index) to hexId(0x40 + index) }
        val profiles =
            chats
                .mapIndexed { index, (_, peerId) -> peerId to profile("Person ${index + 1}") }
                .toMap(mutableMapOf())
        val appState =
            appStateWithDirectChats(
                *chats.toTypedArray(),
                profiles = profiles,
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
            )
        appState.chatFolderPreferences.clearAllForAccount(ACCOUNT_REF)
        val groupIds = chats.map { it.first }
        if (folderFixture == FolderFixture.NONE) {
            val store = appState.chatFolderPreferences
            store.foldersFor(ACCOUNT_REF).forEach { store.deleteFolder(ACCOUNT_REF, it.id) }
        }
        seedFolders(
            appState = appState,
            groupIds = groupIds,
            fixture = folderFixture,
            rtl = rtl,
        )
        return appState to groupIds
    }

    /** Seeds only local folder presentation fixtures, including intersecting memberships for mixed selection. */
    private fun seedFolders(
        appState: WhiteNoiseAppState,
        groupIds: List<String>,
        fixture: FolderFixture,
        rtl: Boolean,
    ) {
        val names =
            when (fixture) {
                FolderFixture.NONE -> emptyList()
                FolderFixture.ONE -> listOf("Close friends and family")
                FolderFixture.MANY ->
                    if (rtl) {
                        listOf(
                            "تنسيق إصدار مشروع مارموت",
                            "خطط العائلة عبر المناطق الزمنية",
                            "أصدقاء المشي والتسلق في عطلة نهاية الأسبوع",
                            "متطوعو المساعدة المتبادلة في الحي",
                            "شركاء مراجعة التصميم والبحث",
                            "تخطيط السفر للمجموعة بأكملها",
                        )
                    } else {
                        listOf(
                            "Project Marmot release coordination",
                            "Family plans across every time zone",
                            "Weekend trail and climbing friends",
                            "Neighborhood mutual aid volunteers",
                            "Design review and research partners",
                            "Travel planning for the whole group",
                        )
                    }
            }
        names.forEachIndexed { index, name ->
            val folder =
                requireNotNull(appState.chatFolderPreferences.createFolder(ACCOUNT_REF, name))
            listOf(groupIds[index % groupIds.size], groupIds[(index + 1) % groupIds.size]).forEach { groupId ->
                appState.chatFolderPreferences.setChatInFolder(
                    accountRef = ACCOUNT_REF,
                    folderId = folder.id,
                    chatId = groupId,
                    included = true,
                )
            }
        }
    }

    private fun hexId(byte: Int): String = byte.toString(16).padStart(2, '0').repeat(32)

    private enum class FolderFixture {
        NONE,
        ONE,
        MANY,
        ;

        /** Seeds a deterministic Off/mixed state for each rendered fixture class. */
        fun initialSelection(groupIds: List<String>): List<String> =
            when (this) {
                NONE -> emptyList()
                ONE -> listOf(groupIds.first())
                MANY -> groupIds.take(2)
            }
    }
}
