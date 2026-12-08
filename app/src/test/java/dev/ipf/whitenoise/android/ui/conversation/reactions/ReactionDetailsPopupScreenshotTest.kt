package dev.ipf.whitenoise.android.ui.conversation.reactions

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The reactor card floats beside the tapped reactions over a dimmed chat, clear of the composer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ReactionDetailsPopupScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Reactions on the newest message open the card upward, above the composer. */
    @Test
    fun newestMessageOpensAboveLight() = capture("reaction_details_popup_newest_light", dark = false, newest = true)

    /** The AMOLED card stays black with the long-press menu's outline. */
    @Test
    fun newestMessageOpensAboveAmoled() {
        capture("reaction_details_popup_newest_amoled", dark = true, amoled = true, newest = true)
    }

    /** Reactions higher in the chat open the card downward, like a dropdown menu. */
    @Test
    fun earlierMessageOpensBelowDark() = capture("reaction_details_popup_earlier_dark", dark = true, newest = false)

    private fun capture(
        name: String,
        dark: Boolean,
        newest: Boolean,
        amoled: Boolean = false,
    ) {
        val state = appState()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize()) {
                        Text(
                            "Weekend plans",
                            Modifier.padding(16.dp),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                            // An earlier message sits near the top of the chat, leaving room for the card below it.
                            verticalArrangement =
                                Arrangement.spacedBy(8.dp, if (newest) Alignment.Bottom else Alignment.Top),
                        ) {
                            Bubble("Anyone up for a hike on Saturday?", mine = false)
                            if (!newest) ReactedBubble(state, "Trailhead at nine, bring water")
                            Bubble("Count me in", mine = true)
                            Bubble("Same, I can drive two people", mine = false)
                            if (newest) ReactedBubble(state, "Trailhead at nine, bring water")
                        }
                        Surface(
                            Modifier.fillMaxWidth().padding(12.dp).height(52.dp),
                            shape = RoundedCornerShape(26.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Box(Modifier.padding(horizontal = 20.dp), contentAlignment = Alignment.CenterStart) {
                                Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithText("${context.getString(R.string.reaction_filter_all)} · 4").assertExists()
        captureScreenRoboImage("src/test/snapshots/$name.png")
    }

    @Composable
    private fun ReactedBubble(
        state: WhiteNoiseAppState,
        text: String,
    ) {
        Column {
            Bubble(text, mine = false)
            Surface(
                Modifier.padding(start = 12.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Text("👍 3  🔥 1", Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
            ReactionDetailsSheet(
                participants = PARTICIPANTS,
                appState = state,
                onRemoveOwnReaction = {},
                onDismissRequest = {},
                readState = ReactionDetailsReadState(viewerAccountId = ACCOUNT_ID),
            )
        }
    }

    @Composable
    private fun Bubble(
        text: String,
        mine: Boolean,
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
            Surface(
                Modifier.widthIn(max = 280.dp),
                shape = RoundedCornerShape(20.dp),
                color =
                    if (mine) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
            ) {
                Text(text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
        }
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
        )

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val PARTICIPANTS =
            listOf(
                ReactionParticipant(ACCOUNT_ID, "👍", 1uL),
                ReactionParticipant("02" + "00".repeat(31), "👍", 2uL),
                ReactionParticipant("03" + "00".repeat(31), "👍", 3uL),
                ReactionParticipant("04" + "00".repeat(31), "🔥", 4uL),
            )
    }
}
