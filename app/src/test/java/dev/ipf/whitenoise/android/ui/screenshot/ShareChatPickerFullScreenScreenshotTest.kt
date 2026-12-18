package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerAccountSheetContent
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerFullScreenContent
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Test
import org.robolectric.annotation.Config

/** Baseline for the dedicated inbound system-share recipient destination. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ShareChatPickerFullScreenScreenshotTest : ShotsComposeTest() {
    @Test fun populatedPickerDark() {
        renderMultiAccountPicker()
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_chat_picker_full_screen_dark.png")
    }

    /** Captures the local-first empty route with its non-destructive offline error. */
    @Test fun emptyOfflinePickerDark() {
        val appState = emptyAppState()
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        controller.publishInitialLoadFailureForTest(
            ErrorPresentation(AppText.Plain("Offline — showing chats on this device"), "operation=SHARE_PICKER"),
        )
        appState.attachChatsController(controller)
        composeRule.setThemedSurface(ShotsLook.Dark) {
            ShareChatPickerFullScreenContent(
                appState = appState,
                requestId = "empty-offline-screenshot",
                payload = SharePayload("Local-first share", emptyList(), "text/plain"),
                onDismiss = {},
                onStage = { _, _ -> true },
            )
        }
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_chat_picker_full_screen_empty_offline_dark.png")
    }

    @Test fun accountChoiceSheetDark() {
        val accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount("work", hexId(0x71)))
        val appState = emptyAppState(accounts = accounts)
        composeRule.setThemedSurface(ShotsLook.Dark) {
            ShareChatPickerAccountSheetContent(
                appState = appState,
                accounts = accounts,
                selectedAccountRef = ACCOUNT_REF,
                onChooseAccount = {},
            )
        }
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_chat_picker_account_sheet_dark.png")
    }

    /** Light filtering keeps only the two explicitly included destinations. */
    @Test fun folderPickerLight() {
        renderMultiAccountPicker(ShotsLook.Light, filtered = true)
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_picker_folder_light.png")
    }

    /** Narrow RTL retains full accessibility labels while visible long names ellipsize at 200% text. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun folderPickerRtlLarge() {
        renderMultiAccountPicker(ShotsLook.DarkLargeRtl, filtered = true)
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_picker_folder_rtl_large.png")
    }

    /** Wide, short layouts share the search row with filters instead of consuming the destination viewport. */
    @Test
    @Config(sdk = [36], qualifiers = "w780dp-h360dp-land-mdpi")
    fun folderPickerLandscapeLarge() {
        renderMultiAccountPicker(ShotsLook(darkTheme = true, fontScale = 2f), filtered = true)
        composeRule.onNodeWithTag("share.destinations").performScrollToNode(hasText("Person 1"))
        composeRule
            .onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/share_picker_folder_landscape_large.png")
    }

    /** Renders the populated multi-account surface at one deterministic density. */
    private fun renderMultiAccountPicker(
        look: ShotsLook = ShotsLook.Dark,
        filtered: Boolean = false,
    ) {
        val chats = (0 until 10).map { index -> hexId(0x20 + index) to hexId(0x40 + index) }
        val profiles =
            chats
                .mapIndexed { index, (_, peerId) ->
                    peerId to profile(displayName = "Person ${index + 1}")
                }.toMap(mutableMapOf())
        val appState =
            appStateWithDirectChats(
                *chats.toTypedArray(),
                profiles = profiles,
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount("work", hexId(0x71))),
            )

        val store = appState.chatFolderPreferences
        store.foldersFor(ACCOUNT_REF)
        val label = if (look.rtl) "تنسيق إصدار المشروع ومراجعات التصميم" else "Release coordination and design reviews"
        val included = setOf(chats.first().first, chats.last().first)
        val folder = requireNotNull(store.commitFolderDraft(ACCOUNT_REF, null, label, "", included, null))
        composeRule.setScaledSurface(look) {
            ShareChatPickerFullScreenContent(
                appState = appState,
                requestId = "screenshot-request",
                payload =
                    SharePayload(
                        text = "Planning notes for tomorrow",
                        streamUris = emptyList(),
                        intentMimeType = "text/plain",
                    ),
                onDismiss = {},
                onStage = { _, _ -> true },
            )
        }
        if (filtered) {
            val filterTag = "destination.filter.${folder.id}"
            composeRule.onNodeWithTag("destination.filters").performScrollToNode(hasTestTag(filterTag))
            composeRule.onNodeWithTag(filterTag).performClick()
        }
    }

    private fun hexId(byte: Int): String = byte.toString(16).padStart(2, '0').repeat(32)
}
