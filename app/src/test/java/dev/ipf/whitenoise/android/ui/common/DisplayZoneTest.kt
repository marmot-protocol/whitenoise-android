package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import dev.ipf.marmotkit.ContentReportFfi
import dev.ipf.marmotkit.ReportReasonFfi
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.EditVersion
import dev.ipf.whitenoise.android.core.zoneWhereTheHourIs
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.notifications.ActiveNotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.StoredAttachmentsUiState
import dev.ipf.whitenoise.android.ui.chats.NotificationProfileBanner
import dev.ipf.whitenoise.android.ui.chats.NotificationProfileQuickActions
import dev.ipf.whitenoise.android.ui.chats.NotificationProfileQuickSheetContent
import dev.ipf.whitenoise.android.ui.conversation.keptMessagePresentations
import dev.ipf.whitenoise.android.ui.conversation.media.FullScreenMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.EditHistoryDialog
import dev.ipf.whitenoise.android.ui.conversation.messages.KeptMessageEntry
import dev.ipf.whitenoise.android.ui.conversation.messages.KeptMessageKey
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.keptMediaTestMessage
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventDateLabel
import dev.ipf.whitenoise.android.ui.profile.ProfileGroupLastMessageRow
import dev.ipf.whitenoise.android.ui.profile.ProfileGroupLastMessageUiState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.NotificationProfilesContent
import dev.ipf.whitenoise.android.ui.settings.StoredAttachmentsActions
import dev.ipf.whitenoise.android.ui.settings.StoredAttachmentsContent
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.waitUntilIdleLooper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.TimeZone

/**
 * A time or date that stays on screen follows the phone into a new time zone. Each test shows one production label,
 * moves the phone from an evening to the next morning, and expects what the same screen shows when it is opened there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DisplayZoneTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val zoneBefore = TimeZone.getDefault()
    private val sentAt = Instant.parse("2025-03-14T06:34:56Z")
    private val seconds = sentAt.epochSecond.toULong()
    private var opened by mutableIntStateOf(0)

    /** Starts every test in a time zone where [sentAt] falls in the evening. */
    @Before
    fun startInTheEvening() = TimeZone.setDefault(TimeZone.getTimeZone(zoneWhereTheHourIs(22, sentAt)))

    /** Restores the JVM default time zone after each test. */
    @After
    fun restoreTheZone() = TimeZone.setDefault(zoneBefore)

    /** A message bubble time updates when the device moves to another time zone. */
    @Test
    fun aMessageBubble() = followsTheZone { Text(rememberedMessageBubbleTime(seconds)) }

    /** The font-size preview clock updates when the device moves to another time zone. */
    @Test
    fun theFontSample() = followsTheZone { Text(rememberedClockTime(seconds)) }

    /** A Nostr event card date updates when the device moves to another time zone. */
    @Test
    fun aNostrEventCard() = followsTheZone { Text(eventDateLabel(sentAt.epochSecond)) }

    /** Message details timestamps update when the device moves to another time zone. */
    @Test
    fun theDetailsOfAMessage() = followsTheZone { MessageDetails(reports = emptyList()) }

    /** Report timestamps inside message details update when the device moves to another time zone. */
    @Test
    fun aReportInTheDetailsOfAMessage() {
        val report =
            ContentReportFfi(
                reportIdHex = "report",
                messageIdHex = MESSAGE_ID,
                messageAuthor = AUTHOR,
                reporter = AUTHOR,
                reason = ReportReasonFfi.SPAM,
                explanation = "",
                reportedAt = seconds + 300uL,
                dismissed = false,
            )
        followsTheZone { MessageDetails(reports = listOf(report)) }
    }

    /** Edit history revision timestamps update when the device moves to another time zone. */
    @Test
    fun aRevisionInTheEditHistory() =
        followsTheZone {
            val versions = listOf(EditVersion("first", "First revision", seconds + 60uL))
            EditHistoryDialog("Original", seconds, EditState("First revision", 1, versions), onDismissRequest = {})
        }

    /** Kept-message overlay timestamps update when the device moves to another time zone. */
    @Test
    fun aKeptMessage() {
        val message = keptMediaTestMessage("image/png", "photo.png")
        val item = message.copy(record = message.record.copy(recordedAt = seconds, receivedAt = seconds))
        val entry = KeptMessageEntry(KeptMessageKey("account", GROUP_A, MESSAGE_ID), item)
        followsTheZone {
            val shown = keptMessagePresentations(listOf(entry), "Design", "You", { false }, { "Alice" })
            Text(shown.getValue(entry.key).timeLabel)
        }
    }

    /** The profile last-message row timestamp updates when the device moves to another time zone. */
    @Test
    fun theLastMessageInAProfile() =
        followsTheZone {
            val found = ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "See you at eight", seconds)
            ProfileGroupLastMessageRow(state = found, onOpen = {}, onRetry = {})
        }

    /** Manage-storage attachment timestamps update when the device moves to another time zone. */
    @Test
    fun aStoredAttachment() {
        val state = emptyAppState()
        val item =
            StoredAttachment(
                GROUP_A,
                MESSAGE_ID,
                MESSAGE_ID,
                0,
                1_024,
                "image/jpeg",
                sentAt.epochSecond,
                "a.jpg",
            )
        followsTheZone {
            StoredAttachmentsContent(
                appState = state,
                storage = ManageStorageUiState(),
                list = StoredAttachmentsUiState(items = listOf(item), complete = true),
                groupIdHex = null,
                onBack = {},
                actions = StoredAttachmentsActions({}, {}, {}, {}, {}),
            )
        }
    }

    /** The full-screen media viewer timestamp updates when the device moves to another time zone. */
    @Test
    fun thePhotoViewer() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        val photo = photoBytes()
        val state = emptyAppState()
        val controller = ConversationController(appState = state, initialGroup = group(GROUP_A))
        val reference =
            attachmentReference("photo.png", "image/png", "a".repeat(64), "b".repeat(64), nonceHex = "c".repeat(24))
        val page = MediaViewerPage(MESSAGE_ID, 0, reference, true, "sender", seconds)
        try {
            followsTheZone(loaded = "photo.png") {
                FullScreenMediaViewer(controller, state, listOf(page), 0, {}, imageBytes = { photo })
            }
        } finally {
            controller.onCleared()
        }
    }

    /** The notification profile banner end time updates when the device moves to another time zone. */
    @Test
    fun theNotificationProfileBanner() = followsTheZone { NotificationProfileBanner(active(), onClick = {}) }

    /** The notification profile list end time updates when the device moves to another time zone. */
    @Test
    fun theNotificationProfileList() {
        followsTheZone { NotificationProfilesContent(listOf(PROFILE), active(), {}, {}, {}, {}) }
    }

    /** The notification profile quick sheet end time updates when the device moves to another time zone. */
    @Test
    fun theNotificationProfileSheet() =
        followsTheZone {
            val actions = NotificationProfileQuickActions({}, { _, _ -> }, {})
            Column { NotificationProfileQuickSheetContent(listOf(PROFILE), active(), PROFILE.id, actions) }
        }

    /**
     * Moves the phone while [content] stays open, then opens [content] again in the new zone and compares both.
     * [loaded] names a text that [content] shows only after a background load.
     */
    private fun followsTheZone(
        loaded: String? = null,
        content: @Composable () -> Unit,
    ) {
        composeRule.setUiOtherContent { key(opened) { Surface { content() } } }
        val evening = openedTexts(loaded)
        changeOnScreen {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneWhereTheHourIs(2, sentAt)))
            DateTimeFormatState.notifyWallClockJump()
        }
        val moved = shownTexts()
        changeOnScreen { opened++ }
        val reopened = openedTexts(loaded)

        assertNotEquals("the label has to depend on the zone", evening, reopened)
        assertEquals("the label that stayed on screen", reopened, moved)
    }

    /**
     * Makes [change] and tells the open screen about it before returning. When background work of a screen ends, the
     * test library lets that thread pass on every plain state change, and `waitForIdle` does not wait for the thread.
     */
    private fun changeOnScreen(change: () -> Unit) = composeRule.runOnIdle { Snapshot.withMutableSnapshot(change) }

    /** The texts of a screen that was just opened, read once [loaded] shows, which `waitForIdle` does not wait for. */
    private fun openedTexts(loaded: String?): List<String> {
        if (loaded != null) composeRule.waitUntilIdleLooper { loaded in shownTexts() }
        return shownTexts()
    }

    /** Every visible and spoken text, in every window. */
    private fun shownTexts(): List<String> {
        composeRule.waitForIdle()
        val any = SemanticsMatcher("any node") { true }
        return composeRule.onAllNodes(any, useUnmergedTree = true).fetchSemanticsNodes(false).flatMap { node ->
            node.config
                .getOrNull(SemanticsProperties.Text)
                .orEmpty()
                .map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
    }

    /** Builds an active manual notification profile ending at [sentAt]. */
    private fun active() =
        ActiveNotificationProfile(
            PROFILE,
            NotificationProfileSource.MANUAL,
            endsAtMs = sentAt.toEpochMilli(),
        )

    /** Renders a message details screen for [sentAt] with optional [reports]. */
    @Composable
    private fun MessageDetails(reports: List<ContentReportFfi>) {
        MessageDetailsScreen(
            record =
                StateRecords.messageRecord(
                    messageIdHex = MESSAGE_ID,
                    groupIdHex = "bb".repeat(32),
                    sender = AUTHOR,
                    plaintext = "Hello",
                    recordedAt = seconds,
                    receivedAt = seconds,
                ),
            status = MessageStatus.Received,
            mine = false,
            senderDisplayName = "Alice",
            senderNpub = "npub1alice",
            senderAvatarUrl = null,
            reactions = emptyList(),
            recipients = emptyList(),
            attachmentLabels = emptyList(),
            onDismissRequest = {},
            onCopy = {},
            mentionDisplayName = null,
            reports = reports,
            reporterName = { "Bob" },
            canDismissReports = false,
            onDismissReport = {},
        )
    }

    /** Encodes a tiny opaque PNG for the media viewer test. */
    private fun photoBytes(): ByteArray =
        ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }

    private companion object {
        val MESSAGE_ID = "aa".repeat(32)
        val AUTHOR = "cc".repeat(32)
        val PROFILE =
            NotificationProfile(
                id = "sleep",
                name = "Sleep",
                allowedChats = emptySet(),
                allowMentions = false,
                schedule = null,
                createdAtMs = 1L,
            )
    }
}
