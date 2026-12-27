@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.translation.LocalConversationTranslation
import dev.ipf.whitenoise.android.translation.MESSAGE_TRANSLATION_PENDING_TEST_TAG
import dev.ipf.whitenoise.android.translation.MESSAGE_TRANSLATION_TOGGLE_TEST_TAG
import dev.ipf.whitenoise.android.translation.MessageTranslationToggle
import dev.ipf.whitenoise.android.translation.MessageTranslationToggleSlotWidth
import dev.ipf.whitenoise.android.translation.TranslationRendition
import dev.ipf.whitenoise.android.translation.TranslationSource
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleBottomAlignmentLine
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReactionSummary
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderAvatarSlot
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageReactionAlignmentScreenshotTest : ShotsComposeV2Test() {
    @Test fun reactionAlignmentLight() = captureGallery("message_reaction_alignment_light")

    /** Dark, right to left, at 1.6x font scale: reactions stay aligned under their bubbles. */
    @Test fun reactionAlignmentDarkLargeRtl() =
        captureGallery(
            "message_reaction_alignment_dark_large_rtl",
            look = ShotsLook(darkTheme = true, fontScale = 1.6f, rtl = true),
        )

    @Test fun reactionAlignmentWithTranslationLight() {
        captureGallery("message_reaction_alignment_translation_light", translated = true)
    }

    @Test fun reactionAlignmentWithPendingTranslationLight() {
        captureGallery("message_reaction_alignment_pending_light", pending = true)
    }

    /** AMOLED, right to left, with the original text shown after translation: reactions stay aligned. */
    @Test fun reactionAlignmentWithOriginalShownAmoledRtl() =
        captureGallery(
            "message_reaction_alignment_original_amoled_rtl",
            look = ShotsLook(darkTheme = true, amoled = true, rtl = true),
            translated = true,
            showTranslation = false,
        )

    /** Seed real pending/completed sessions and assert the expected controls before capturing alignment. */
    private fun captureGallery(
        name: String,
        look: ShotsLook = ShotsLook.Light,
        translated: Boolean = false,
        pending: Boolean = false,
        showTranslation: Boolean = true,
    ) {
        composeRule.setScaledContent(look) {
            val scope = rememberCoroutineScope()
            val session =
                remember {
                    ConversationTranslationSession(
                        scope,
                        { if (pending) awaitCancellation() else error("No translation requested") },
                        { true },
                    ).apply {
                        if (translated) {
                            renditions[OUTGOING_SOURCE] = TranslationRendition("Sieht gut aus", showTranslation)
                            renditions[INCOMING_SOURCE] =
                                TranslationRendition("Kannst du die Datei prüfen?", showTranslation)
                        }
                        if (pending) {
                            request(OUTGOING_SOURCE)
                            request(INCOMING_SOURCE)
                        }
                    }
                }
            CompositionLocalProvider(LocalConversationTranslation provides session) {
                ReactionAlignmentGallery()
            }
        }

        composeRule.onAllNodesWithTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG).assertCountEquals(if (translated) 2 else 0)
        composeRule.onAllNodesWithTag(MESSAGE_TRANSLATION_PENDING_TEST_TAG).assertCountEquals(if (pending) 2 else 0)
        composeRule.onNodeWithTag(GALLERY_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    @Composable
    private fun ReactionAlignmentGallery() {
        Surface(modifier = Modifier.width(360.dp).testTag(GALLERY_TAG)) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                IncomingReactionExample()
                OutgoingReactionExample()
            }
        }
    }

    /** Keep the incoming avatar, bubble-bottom alignment and side translation toggle in the production order. */
    @Composable
    private fun IncomingReactionExample() {
        Text("Incoming", style = MaterialTheme.typography.labelMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MessageSenderAvatarSlot(
                showSenderAvatar = true,
                title = "Alex",
                seed = "alex",
                pictureUrl = null,
                enabled = true,
                alignToBubbleBottom = true,
                onClick = {},
            )
            Column(
                modifier = Modifier.widthIn(max = 220.dp).alignBy(MessageBubbleBottomAlignmentLine),
                horizontalAlignment = Alignment.Start,
            ) {
                ShotsBubbleFrame(mine = false) {
                    Text(text = "Can you review the file?", style = MaterialTheme.typography.bodyLarge)
                }
                MessageReactionSummary(
                    tallies = listOf(ReactionTally(emoji = "👍", count = 2, mine = true)),
                    mine = false,
                    onClick = {},
                )
            }
            MessageTranslationToggle(
                listOf(INCOMING_SOURCE),
                Modifier.width(MessageTranslationToggleSlotWidth).alignBy { it.measuredHeight },
            )
        }
    }

    /** Keep the outgoing bubble at the end of its row, with the translation toggle on its start side. */
    @Composable
    private fun ColumnScope.OutgoingReactionExample() {
        Text(
            text = "Outgoing",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.align(Alignment.End),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            MessageTranslationToggle(
                listOf(OUTGOING_SOURCE),
                Modifier.width(MessageTranslationToggleSlotWidth).alignBy { it.measuredHeight },
            )
            Column(
                modifier = Modifier.widthIn(max = 220.dp).alignBy(MessageBubbleBottomAlignmentLine),
                horizontalAlignment = Alignment.End,
            ) {
                ShotsBubbleFrame(mine = true) {
                    Text(text = "Looks good to me", style = MaterialTheme.typography.bodyLarge)
                }
                MessageReactionSummary(
                    tallies = listOf(ReactionTally(emoji = "❤️", count = 3, mine = false)),
                    mine = true,
                    onClick = {},
                )
            }
        }
    }

    private companion object {
        const val GALLERY_TAG = "message-reaction-alignment-gallery"
        val INCOMING_SOURCE = TranslationSource("incoming", "Can you review the file?", "de")
        val OUTGOING_SOURCE = TranslationSource("outgoing", "Looks good to me", "de")
    }
}
