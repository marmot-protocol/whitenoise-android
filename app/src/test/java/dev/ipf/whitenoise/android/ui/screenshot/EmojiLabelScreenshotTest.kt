package dev.ipf.whitenoise.android.ui.screenshot

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.ui.CustomEmoji
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.LocalReceivedEmoji
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.conversation.PollCard
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionPillRow
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class EmojiLabelScreenshotTest : ShotsComposeV2Test() {
    @Test fun namesAndQuotesLight() = capture("emoji_labels_light")

    @Test fun pollArtworkLight() = capturePoll("emoji_poll_light")

    /** Poll artwork stays aligned in dark, right-to-left, enlarged text. */
    @Test fun pollArtworkLargeRtl() = capturePoll("emoji_poll_large_rtl", rtl = true)

    @Test fun reactionArtworkDoesNotBorrowMessageDefinition() {
        val local = localEmoji()
        val enclosing = ReceivedEmoji(mapOf(":remote:" to EmojiArt.Bundled(R.drawable.builtin_emoji_wn)), emptySet())
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalCustomEmoji provides local, LocalReceivedEmoji provides enclosing) {
                    Surface(Modifier.width(360.dp).testTag("reactions")) {
                        ReactionPillRow(
                            tallies =
                                listOf(
                                    ReactionTally(":remote:", 1, mine = false),
                                    ReactionTally(":party:", 2, mine = true),
                                    ReactionTally(":wn:", 1, mine = false),
                                ),
                            enabled = true,
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag("reactions")
            .captureRoboImage("src/test/snapshots/emoji_reaction_source_isolation.png")
    }

    @Test fun localArtworkReplacesReceivedArtworkAndKeepsAccessibleText() {
        val local = localEmoji()
        val received = ReceivedEmoji(mapOf(":party:" to EmojiArt.Bundled(R.drawable.builtin_emoji_wn)), emptySet())
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalCustomEmoji provides local, LocalReceivedEmoji provides received) {
                    EmojiLabel(
                        "Ada :party: :unknown: :wn:",
                        Modifier.testTag("name"),
                    )
                }
            }
        }
        composeRule.onNodeWithTag("name").assertTextEquals("Ada :party: :unknown: :wn:")
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithTag("name").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.size)
        val placeholders = layouts.single().placeholderRects.filterNotNull()
        assertEquals(2, placeholders.size)
        val center = placeholders.first().center
        val pixels = composeRule.onNodeWithTag("name").captureToImage().toPixelMap()
        assertEquals(0xFFEF6C00.toInt(), pixels[center.x.toInt(), center.y.toInt()].toArgb())
    }

    @Test fun identityLabelsDoNotRenderAnEnclosingMessagesArtwork() {
        val enclosing = ReceivedEmoji(mapOf(":remote:" to EmojiArt.Bundled(R.drawable.builtin_emoji_wn)), emptySet())
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalReceivedEmoji provides enclosing) {
                    EmojiLabel("Ada :remote:", Modifier.testTag("name"))
                }
            }
        }
        composeRule.onNodeWithTag("name").assertTextEquals("Ada :remote:")
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithTag("name").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.size)
        assertEquals(0, layouts.single().placeholderRects.count { it != null })
    }

    private fun capture(name: String) {
        val quote = ReceivedEmoji(mapOf(":remote:" to EmojiArt.Bundled(R.drawable.builtin_emoji_marmot)), emptySet())
        // A different containing message must never redefine a profile name or the quoted message.
        val enclosing = ReceivedEmoji(mapOf(":remote:" to EmojiArt.Bundled(R.drawable.builtin_emoji_wn)), emptySet())
        val local = localEmoji()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalCustomEmoji provides local,
                    LocalReceivedEmoji provides enclosing,
                ) {
                    Surface(Modifier.width(360.dp).testTag("labels")) {
                        Column(Modifier.padding(16.dp)) {
                            EmojiLabel("Team :party: :wn:", style = MaterialTheme.typography.headlineSmall)
                            EmojiLabel("About :marmot: · :remote: · :unknown: · `:party:`")
                            PersonRow("Ada :party:", "npub1fixture", "ada", null)
                            ReplyPreviewCard(
                                senderTitle = "Ada :party: :remote:",
                                isOwn = false,
                                body = "Quoted :remote: :party: `:remote:`",
                                mediaKind = ReplyMediaKind.None,
                                onClick = null,
                                onDismiss = null,
                                receivedEmoji = quote,
                            )
                            ReplyPreviewCard(
                                senderTitle = "Unloaded source",
                                isOwn = false,
                                body = "Fallback :remote: :unknown:",
                                mediaKind = ReplyMediaKind.None,
                                onClick = null,
                                onDismiss = null,
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("labels").captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun localEmoji(): CustomEmojiSet {
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFEF6C00.toInt()) }
        return CustomEmojiSet(listOf(CustomEmoji(":party:", File("party.png"), image.asImageBitmap())))
    }

    private fun capturePoll(
        name: String,
        rtl: Boolean = false,
    ) {
        val local = localEmoji()
        composeRule.setContent {
            ShotsTheme(darkTheme = rtl, fontScale = if (rtl) 1.6f else 1f, rtl = rtl) {
                CompositionLocalProvider(LocalCustomEmoji provides local) {
                    Surface(Modifier.width(360.dp).testTag("poll")) {
                        PollCard(
                            poll =
                                PollProjectionFfi(
                                    question = "Choose :party: :wn:",
                                    options =
                                        listOf(
                                            PollOptionResultFfi("a", "Local :party:", 2uL),
                                            PollOptionResultFfi("b", "Builtin :marmot: :unknown:", 1uL),
                                        ),
                                    pollType = PollTypeFfi.SINGLE_CHOICE,
                                    participants = 3uL,
                                    localSelection = listOf("a"),
                                    creator = "fixture",
                                    endsAt = null,
                                    open = true,
                                ),
                            canVote = false,
                            onVote = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("poll").captureRoboImage("src/test/snapshots/$name.png")
    }
}
