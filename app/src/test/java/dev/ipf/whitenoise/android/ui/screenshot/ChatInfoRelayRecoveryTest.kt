package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.group.ChatDetailsDestination
import dev.ipf.whitenoise.android.ui.group.ChatDetailsSubScreens
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatusSection
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.LocalChatDetailsSubScreens
import dev.ipf.whitenoise.android.ui.group.detailsController
import dev.ipf.whitenoise.android.ui.group.detailsGroup
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.github.takahirom.roborazzi.captureScreenRoboImage as captureRoboImage

@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ChatInfoRelayRecoveryTest : ShotsComposeTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The retired chat's visible warning opens a recovery explanation with access to account Relays. */
    @Test fun missingSuccessorShowsRecovery() = verifyRecovery(ShotsLook.Amoled, "amoled")

    /** The guidance and its two dialog controls fit at double text size with right-to-left layout. */
    @Test fun missingSuccessorShowsRecoveryInLargeRtl() {
        RuntimeEnvironment.setFontScale(2f)
        try {
            verifyRecovery(ShotsLook.AmoledLargeRtl, "large_rtl")
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    /** Keeps the guidance open when configuration changes recreate the composition. */
    @Test fun openRecoveryDialogSurvivesStateRestoration() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            ShotsTheme {
                ChatEncryptionStatusSection(ChatEncryptionStatus.UPGRADED_NOT_RECEIVED, onOpenAccountRelays = {})
            }
        }
        composeRule.onNodeWithTag("chat_info.relay_recovery").performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText(context.getString(R.string.chat_encryption_relay_recovery)).assertIsDisplayed()
    }

    /** The other known statuses remain informational, even when the caller provides account navigation. */
    @Test fun otherEncryptionStatesOfferNoRelayRecovery() {
        val status = mutableStateOf(ChatEncryptionStatus.UPGRADING)
        composeRule.setScaledSurface {
            ChatEncryptionStatusSection(status.value, onOpenAccountRelays = {})
        }
        val warningTitle = context.getString(R.string.chats_check_relays)
        val warning = composeRule.onNodeWithContentDescription(warningTitle)
        val informationalStatuses =
            listOf(
                ChatEncryptionStatus.UPGRADING,
                ChatEncryptionStatus.QUANTUM_SAFE,
                ChatEncryptionStatus.UPGRADED_DISMISSED,
            )
        informationalStatuses.forEach { state ->
            composeRule.runOnIdle { status.value = state }
            composeRule.onNodeWithText(context.getString(state.titleRes)).assertIsDisplayed()
            warning.assertDoesNotExist()
            composeRule.onNodeWithTag("chat_info.open_relays").assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.chat_encryption_relay_hint)).assertDoesNotExist()
        }
    }

    /** The normal and large RTL cards offer direct navigation without first opening the warning dialog. */
    private fun openRelaysFromCard() {
        composeRule
            .onNodeWithText(context.getString(R.string.chat_encryption_relay_hint))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("chat_info.open_relays")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
    }

    /** Exercises both exits from the real Chat Info recovery dialog and the inline shortcut. */
    @OptIn(ExperimentalRoborazziApi::class)
    private fun verifyRecovery(
        look: ShotsLook,
        suffix: String,
    ) {
        val fixture =
            detailsController(
                detailsGroup().copy(
                    reinitialized = true,
                    successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
                ),
            )
        var relaysOpened = 0
        val navigation =
            object : ChatDetailsSubScreens {
                override val current: ChatDetailsDestination? = null
                override val onOpenAccountRelays: () -> Unit = { relaysOpened++ }

                override fun open(destination: ChatDetailsDestination) = Unit

                override fun close() = Unit
            }
        try {
            composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalChatDetailsSubScreens provides navigation) {
                    GroupDetailsScreen(fixture.appState, fixture.controller, onBack = {}, onLeft = {})
                }
            }
            val title = context.getString(R.string.chat_encryption_unavailable_title)
            composeRule.onNodeWithText(title).performScrollTo().assertIsDisplayed()
            captureRoboImage("src/test/snapshots/chat_info_relay_recovery_$suffix.png")
            val warning = composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays))
            warning
                .assertHasClickAction()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .performClick()
            val guide = composeRule.onNodeWithText(context.getString(R.string.chat_encryption_relay_recovery))
            val relays = composeRule.onNodeWithText(context.getString(R.string.relays))
            val cancel = composeRule.onNodeWithText(context.getString(R.string.cancel))
            guide.assertIsDisplayed()
            relays.assertIsDisplayed()
            cancel.assertIsDisplayed()
            captureRoboImage("src/test/snapshots/chat_info_relay_recovery_dialog_$suffix.png")
            cancel.performClick()
            guide.assertDoesNotExist()
            assertEquals(0, relaysOpened)
            warning.performClick()
            relays.performClick()
            guide.assertDoesNotExist()
            assertEquals(1, relaysOpened)
            openRelaysFromCard()
            assertEquals(2, relaysOpened)
        } finally {
            composeRule.runOnIdle { fixture.controller.onCleared() }
        }
    }
}
