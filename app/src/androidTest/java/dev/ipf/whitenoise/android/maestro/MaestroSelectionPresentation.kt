package dev.ipf.whitenoise.android.maestro

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupPhotoMenu
import dev.ipf.whitenoise.android.ui.conversation.ConversationInitialLoadingOverlay
import dev.ipf.whitenoise.android.ui.conversation.TtsTransportBarContent
import dev.ipf.whitenoise.android.ui.conversation.share.ContactPreviewScreen
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.group.GroupDisbandConfirmDialog
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingSavedAccountUi
import dev.ipf.whitenoise.android.ui.onboarding.RetainedProfilesSheet
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingPicker

/** Production pickers verify selected callback payloads; platform acquisition remains a separate boundary. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroSelectionPresentation(fixture: MaestroPresentationFixture) {
    when {
        fixture.scenario.startsWith("selection-contact-") -> ContactSelection(fixture)
        fixture.scenario.startsWith("selection-retained-") -> RetainedSelection(fixture)
        fixture.scenario.startsWith("selection-autoread-") -> AutoReadSelection(fixture)
        fixture.scenario.startsWith("selection-disband-") ->
            GroupDisbandConfirmDialog(
                onConfirm = { fixture.finish("confirm") },
                onDismiss = { fixture.finish("dismiss") },
            )
        fixture.scenario.startsWith("selection-photo-") -> PhotoSelection(fixture)
        fixture.scenario == "selection-transport-rate" -> TransportSelection(fixture)
        fixture.scenario == "selection-conversation-loading" -> ConversationInitialLoadingOverlay(visible = true)
        else -> error("Unknown selection presentation")
    }
}

/** The shared chat picker of read-aloud, inheriting On from the device: the kit closes the dialog before it selects. */
@Composable
@Suppress("FunctionNaming")
private fun AutoReadSelection(fixture: MaestroPresentationFixture) {
    val cancel = fixture.scenario == "selection-autoread-cancel"
    ScopedSettingPicker(
        TTS_AUTO_READ,
        ScopedSettingEditRequest(
            level = SettingLevel.Chat,
            explicit = false,
            parent = ResolvedSetting(true, SettingSource.Device, true),
            onDismiss = { if (cancel) fixture.finish("dismiss") else fixture.record("dismiss") },
            onSelect = {
                val expected =
                    when (fixture.scenario) {
                        "selection-autoread-on" -> true
                        "selection-autoread-off" -> false
                        else -> null
                    }
                check(it == expected)
                fixture.finish("override-selected")
            },
        ),
    )
}

@Composable
@Suppress("FunctionNaming")
private fun TransportSelection(fixture: MaestroPresentationFixture) {
    TtsTransportBarContent(
        state =
            TtsState.Paused(
                chunkIndex = 1,
                chunkCount = 3,
                messageIndex = 0,
                messageCount = 1,
                sentenceIndexWithinMessage = 1,
                sentenceCountWithinMessage = 3,
                messagePreview = "Fixture message",
            ),
        rateOverride = 1f,
        activeRate = 1f,
        onPause = {},
        onResume = {},
        onPreviousSentence = {},
        onNextSentence = {},
        onPreviousMessage = { fixture.record("previous-message") },
        onNextMessage = { fixture.record("next-message") },
        onRateSelected = {
            check(it == null)
            fixture.finish("default-selected")
        },
        onStop = {},
    )
}

@Composable
@Suppress("FunctionNaming")
private fun ContactSelection(fixture: MaestroPresentationFixture) {
    val empty = fixture.scenario == "selection-contact-empty"
    val contact =
        SharedContact(
            "Fixture Contact",
            if (empty) null else "+15550100",
            if (empty) null else "fixture@example.invalid",
        )
    ContactPreviewScreen(contact = contact, onDismiss = { fixture.finish("dismiss") }, onSend = {
        val expected =
            when (fixture.scenario) {
                "selection-contact-phone" -> contact.copy(email = null)
                "selection-contact-email" -> contact.copy(phone = null)
                else -> contact
            }
        check(it == expected && !empty)
        fixture.finish("contact-selected")
    })
}

@Composable
@Suppress("FunctionNaming")
private fun RetainedSelection(fixture: MaestroPresentationFixture) {
    val accounts =
        listOf(
            OnboardingSavedAccountUi("one", "11".repeat(32), "Fixture One", "fixture-one", null),
            OnboardingSavedAccountUi("two", "22".repeat(32), "Fixture Two", "fixture-two", null),
        )
    RetainedProfilesSheet(
        accounts = accounts,
        enabled = fixture.scenario != "selection-retained-disabled",
        onSelect = {
            check(it == accounts[1] && fixture.scenario == "selection-retained-pick")
            fixture.finish("profile-selected")
        },
        onDismiss = { fixture.finish("dismiss") },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun PhotoSelection(fixture: MaestroPresentationFixture) {
    // Match the production trigger's bounded anchor rather than an entire-screen menu anchor.
    Box(Modifier.size(48.dp)) {
        NewGroupPhotoMenu(
            expanded = true,
            hasImage = true,
            onDismiss = { fixture.record("menu-dismissed") },
            onPhotos = { fixture.finish("photos") },
            onFiles = { fixture.finish("files") },
            onWeb = { fixture.finish("web") },
            onEmoji = { fixture.finish("emoji") },
            onRemove = { fixture.finish("remove") },
        )
    }
}
