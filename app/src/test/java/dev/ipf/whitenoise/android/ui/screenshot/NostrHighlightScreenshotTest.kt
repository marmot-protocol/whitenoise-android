package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.conversation.nostr.KIND_HIGHLIGHT
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCard
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardModel
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for NIP-84 kind 9802 highlight cards and structured reader (#5168). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class NostrHighlightScreenshotTest : ShotsComposeV2Test() {
    @Test
    fun highlightCardLight() {
        val card = sampleHighlightCard()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface {
                    Box(Modifier.padding(16.dp)) {
                        NostrEventCard(
                            state = NostrEventCardState.Loaded(card),
                            authorDisplayName = ::resolveName,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            onRetry = {},
                            onCopy = {},
                            onOpen = {},
                            onReadNote = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/nostr_highlight_card_light.png")
    }

    @Test
    fun highlightReaderLight() {
        captureReader("nostr_highlight_reader_light.png", dark = false, amoled = false, rtl = false)
    }

    @Test
    fun highlightReaderAmoledRtl() {
        captureReader("nostr_highlight_reader_amoled_rtl.png", dark = true, amoled = true, rtl = true)
    }

    private fun captureReader(
        fileName: String,
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
    ) {
        val card = sampleHighlightCard()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    NostrEventReaderScreen(
                        card = card,
                        document = null,
                        parsing = false,
                        authorDisplayName = ::resolveName,
                        mentionDisplayName = ::resolveName,
                        onNostrProfileTap = {},
                        onCopyReference = {},
                        onOpenExternal = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$fileName")
    }

    private fun sampleHighlightCard(): NostrEventCardModel =
        NostrEvent(
            id = "f".repeat(64),
            pubkey = "0".repeat(64),
            createdAt = 1_750_000_000L,
            kind = KIND_HIGHLIGHT,
            tags =
                listOf(
                    listOf(
                        "context",
                        "Privacy is necessary for an open society in the electronic age. Privacy is not secrecy.",
                    ),
                    listOf("comment", "Still the clearest distinction between privacy and secrecy."),
                    listOf("p", AUTHOR_PUBKEY, "", "author"),
                    listOf("r", "https://example.org/essays/privacy", "source"),
                ),
            content = "Privacy is necessary for an open society in the electronic age.",
            sig = "9".repeat(128),
        ).toCardModel()

    private fun resolveName(pubkey: String): String = if (pubkey == AUTHOR_PUBKEY) "Eric Hughes" else "Alex"

    private companion object {
        val AUTHOR_PUBKEY = "a".repeat(64)
    }
}
