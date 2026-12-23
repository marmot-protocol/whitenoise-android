package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_DETAILS_LIST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_DETAILS_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsRecipient
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageRecipientIdentity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArraySet

/** The delivery list of a message you sent: one card for every recipient, built only where it is on screen. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MessageDetailsRecipientsScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    private val resolved = CopyOnWriteArraySet<String>()
    private val requestedPictures = CopyOnWriteArraySet<String>()

    /** Records every picture request instead of fetching it. */
    @Before fun recordPictureRequests() {
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            requestedPictures += url
            error("synthetic offline request")
        }
    }

    /** Restores the production picture loader. */
    @After fun restorePictureLoader() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** Opening the page in a group of 500 looks up and requests pictures only for the rows near the screen. */
    @Test fun aLargeGroupBuildsOnlyTheRowsNearTheScreen() {
        show(ShotsLook.Light, count = 500, pictures = true)

        composeRule.onNodeWithText(name(1)).assertIsDisplayed()
        composeRule.waitUntil(WAIT_MS) { picture(1) in requestedPictures }
        assertTrue("opening resolved ${resolved.size} recipients", resolved.size < MAX_BUILT_ROWS)

        composeRule.onNodeWithTag(MESSAGE_DETAILS_LIST_TAG).performScrollToNode(hasText(name(100)))
        composeRule.onNodeWithText(name(100)).assertIsDisplayed()
        composeRule.onNodeWithTag(MESSAGE_DETAILS_LIST_TAG).performScrollToIndex(500)
        composeRule.onNodeWithText(name(500)).assertIsDisplayed()
        composeRule.waitForIdle()
        assertTrue("a picture was requested for an unbuilt row", resolved.containsAll(requestedPictures.map(::owner)))
        assertTrue("row 300 was never on screen", name(300) !in resolved)
    }

    /** Recipients keep the roster order and touch each other, so the card has no gap between rows. */
    @Test fun rowsKeepTheRosterOrderWithoutGaps() {
        show(ShotsLook.Light, count = 3)
        val tops = (1..3).map { composeRule.onNodeWithText(name(it)).getBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
        assertEquals((tops[1] - tops[0]).value, (tops[2] - tops[1]).value, 0f)
    }

    /** A single recipient still gets a card with all four corners. */
    @Test fun oneRecipientLight() = capture("one_light", ShotsLook.Light, count = 1)

    /** On black, a single recipient's card is a closed outline. */
    @Test fun oneRecipientAmoled() = capture("one_amoled", ShotsLook.Amoled, count = 1)

    /** Several recipients read as one light card. */
    @Test fun manyRecipientsLight() = capture("many_light", ShotsLook.Light, count = 12)

    /** Several recipients read as one dark card. */
    @Test fun manyRecipientsDark() = capture("many_dark", ShotsLook.Dark, count = 12)

    /** On black, the outline runs down the sides without a line between rows. */
    @Test fun manyRecipientsAmoled() = capture("many_amoled", ShotsLook.Amoled, count = 12)

    /** The end of the list closes the card with its bottom corners and outline. */
    @Test fun manyRecipientsAmoledEnd() = capture("many_amoled_end", ShotsLook.Amoled, count = 12, scrollToEnd = true)

    /** At the end of the list the top bar has its scrolled color, also when the list was not dragged there. */
    @Test fun manyRecipientsLightEnd() = capture("many_light_end", ShotsLook.Light, count = 12, scrollToEnd = true)

    /** Large right-to-left text keeps the shared card and its row order. */
    @Test fun manyRecipientsAmoledLargeRtl() = capture("many_amoled_large_rtl", ShotsLook.AmoledLargeRtl, count = 12)

    /** Records the page for [count] recipients, from its start or its end. */
    private fun capture(
        name: String,
        look: ShotsLook,
        count: Int,
        scrollToEnd: Boolean = false,
    ) {
        show(look, count)
        if (scrollToEnd) composeRule.onNodeWithTag(MESSAGE_DETAILS_LIST_TAG).performScrollToIndex(count)
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(MESSAGE_DETAILS_TAG)
            .captureRoboImage("src/test/snapshots/message_details_recipients_$name.png")
    }

    /** Opens the page on a message you sent to [count] people. */
    private fun show(
        look: ShotsLook,
        count: Int,
        pictures: Boolean = false,
    ) {
        val recipients = (1..count).map { recipient(it, pictures) }
        composeRule.setThemedContent(look) {
            MessageDetailsScreen(
                record = sentRecord,
                status = MessageStatus.Sent,
                mine = true,
                senderDisplayName = "Alice",
                senderNpub = "npub1alice",
                senderAvatarUrl = null,
                reactions = emptyList(),
                recipients = recipients,
                attachmentLabels = emptyList(),
                onDismissRequest = {},
                onCopy = {},
                mentionDisplayName = null,
            )
        }
        composeRule.waitForIdle()
    }

    /** A synthetic recipient that records when a row asks for its identity. */
    private fun recipient(
        number: Int,
        pictures: Boolean,
    ) = MessageDetailsRecipient(key = "member-$number") {
        resolved += name(number)
        MessageRecipientIdentity(
            title = name(number),
            seed = number.toString().padStart(64, '0'),
            avatarUrl = if (pictures) picture(number) else null,
        )
    }

    private companion object {
        const val WAIT_MS = 5_000L

        /** A 780 dp screen fits about ten rows; the rest is the list's own look-ahead. */
        const val MAX_BUILT_ROWS = 30

        /** The display name of recipient [number]. */
        fun name(number: Int) = "Person $number"

        /** The picture address of recipient [number]. */
        fun picture(number: Int) = "https://cdn.example.invalid/$number.png"

        /** The display name behind a [picture] address. */
        fun owner(url: String) = name(url.substringAfterLast('/').substringBefore('.').toInt())

        val sentRecord =
            AppMessageRecordFfi(
                invalidated = false,
                messageIdHex = "aa".repeat(32),
                direction = "sent",
                groupIdHex = "bb".repeat(32),
                sender = "cc".repeat(32),
                plaintext = "See you at the garden at six.",
                contentTokens =
                    MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = byteArrayOf()),
                kind = 9uL,
                tags = emptyList(),
                sourceEpoch = null,
                retentionSeconds = null,
                retentionExpiresAt = null,
                recordedAt = 1_800_000_000uL,
                receivedAt = 1_800_000_000uL,
                sticker = null,
            )
    }
}
