package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.ShellTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.common.ErrorContent
import dev.ipf.whitenoise.android.ui.common.LoadingScreen
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.conversation.ConversationTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.conversation.DaySeparator
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class MediaSaveConfirmationScreenshotTest : ShotsComposeTest() {
    @Test fun mediaSaveConfirmationGlobal() {
        composeRule.setThemedContent {
            ShellTransientNoticeLayout(
                notice =
                    TransientNotice(
                        id = 1L,
                        title = AppText.Resource(R.string.shared_media_saved),
                        kind = TransientNoticeKind.Confirmation,
                    ),
                modifier = Modifier.testTag(GLOBAL_TAG),
                persistentTopContent = { WhiteNoiseTopBar(title = "Media library", onBack = {}) },
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {}
            }
        }
        composeRule.onNodeWithTag(GLOBAL_TAG).captureRoboImage("src/test/snapshots/media_save_confirmation_global.png")
    }

    @Test fun mediaSaveConfirmationConversation() {
        renderConversationConfirmation()
        composeRule
            .onNodeWithTag(CONVERSATION_TAG)
            .captureRoboImage("src/test/snapshots/media_save_confirmation_conversation.png")
    }

    /** The conversation confirmation keeps its layout with large text, dark theme and RTL direction. */
    @Test fun mediaSaveConfirmationConversationLargeTextDarkRtl() {
        renderConversationConfirmation(
            look = ShotsLook(darkTheme = true, fontScale = 1.5f, rtl = true),
            contentHeight = 200,
        )
        composeRule
            .onNodeWithTag(CONVERSATION_TAG)
            .captureRoboImage("src/test/snapshots/media_save_confirmation_conversation_large_dark_rtl.png")
    }

    @Test fun mediaSaveConfirmationConversationAmoledImeConstrained() {
        // The real conversation scaffold gives this layout only the viewport
        // left above the IME. Keep that remaining height deliberately tight so
        // the notice, day separator, and latest row cannot hide an overlap.
        renderConversationConfirmation(look = ShotsLook.Amoled, contentHeight = 144)
        composeRule
            .onNodeWithTag(CONVERSATION_TAG)
            .captureRoboImage("src/test/snapshots/media_save_confirmation_conversation_amoled_ime.png")
    }

    /** The loading screen shares the conversation transient-notice frame. */
    @Test fun conversationTransientLoading() {
        captureConversationState(ConversationFixtureState.Loading, "conversation_transient_loading.png")
    }

    /** The empty conversation state shares the conversation transient-notice frame. */
    @Test fun conversationTransientEmpty() {
        captureConversationState(ConversationFixtureState.Empty, "conversation_transient_empty.png")
    }

    @Test fun conversationTransientControllerError() =
        captureConversationState(
            ConversationFixtureState.ControllerError,
            "conversation_transient_controller_error.png",
        )

    private fun renderConversationConfirmation(
        look: ShotsLook = ShotsLook.Light,
        contentHeight: Int = 160,
    ) {
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxWidth().testTag(CONVERSATION_TAG)) {
            AlpineNoticeFrame(
                noticeId = 1L,
                contentModifier =
                    Modifier
                        .fillMaxWidth()
                        .height(contentHeight.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column {
                    DaySeparator("Today")
                    Text(
                        "Latest message remains visible",
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }

    private fun captureConversationState(
        state: ConversationFixtureState,
        fileName: String,
    ) {
        composeRule.setThemedSurface(modifier = Modifier.fillMaxWidth().testTag(CONVERSATION_STATE_TAG)) {
            AlpineNoticeFrame(noticeId = 2L, contentModifier = Modifier.fillMaxWidth().height(240.dp)) {
                ConversationFixtureContent(state)
            }
        }
        composeRule.onNodeWithTag(CONVERSATION_STATE_TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    @Composable
    private fun AlpineNoticeFrame(
        noticeId: Long,
        contentModifier: Modifier,
        content: @Composable () -> Unit,
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text("Alpine group", style = MaterialTheme.typography.titleMedium)
            }
            ConversationTransientNoticeLayout(
                notice =
                    TransientNotice(
                        id = noticeId,
                        title = AppText.Resource(R.string.shared_media_saved),
                        conversation = ConversationNoticeDestination("account-a", "group-a"),
                        kind = TransientNoticeKind.Confirmation,
                    ),
                accountRef = "account-a",
                groupIdHex = "group-a",
                modifier = contentModifier,
                content = { content() },
            )
        }
    }

    private companion object {
        const val GLOBAL_TAG = "media-save-global-confirmation"
        const val CONVERSATION_TAG = "media-save-conversation-confirmation"
        const val CONVERSATION_STATE_TAG = "conversation-transient-state"
    }
}

private enum class ConversationFixtureState {
    Loading,
    Empty,
    ControllerError,
}

@Composable
private fun ConversationFixtureContent(state: ConversationFixtureState) {
    when (state) {
        ConversationFixtureState.Loading -> LoadingScreen()
        ConversationFixtureState.Empty ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No messages yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        ConversationFixtureState.ControllerError ->
            ErrorContent(
                title = "Couldn't load conversation",
                error =
                    ErrorPresentation(
                        message = AppText.Plain("Couldn't refresh this conversation"),
                        report = "operation=CONVERSATION_INITIAL_LOAD\nerror=CONNECTIVITY",
                    ),
                onRetry = {},
            )
    }
}
