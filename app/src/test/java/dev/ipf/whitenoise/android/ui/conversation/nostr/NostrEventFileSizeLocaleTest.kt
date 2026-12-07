package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * A shared file's size follows the app's language even when the device's differs, as with a per-app language on
 * Android 11 and 12, where only the activity's context carries the app language and the application context keeps the
 * device's. The card and the reader must both write it as Manage storage does on that screen.
 */
@RunWith(AndroidJUnit4::class)
class NostrEventFileSizeLocaleTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The card's detail line writes 2,048 bytes in German while the application context stays English. */
    @Test
    fun cardWritesTheSizeInTheAppLanguage() {
        val card = fileEvent().toCardModel()
        composeRule.setContent {
            InAppLanguage(Locale.GERMANY) {
                NostrEventCard(NostrEventCardState.Loaded(card), { "Alex" }, Color.Black, {}, {}, {})
            }
        }

        composeRule.onAllNodesWithText(GERMAN_SIZE, substring = true).assertCountEquals(1)
    }

    /** The reader's details write the same German size as the card. */
    @Test
    fun readerWritesTheSizeInTheAppLanguage() {
        val card = fileEvent().toCardModel()
        composeRule.setContent {
            InAppLanguage(Locale.GERMANY) {
                NostrEventReaderScreen(card, null, false, { "Alex" }, { null }, {}, onDismiss = {})
            }
        }

        composeRule.onAllNodesWithText(GERMAN_SIZE, substring = true).assertCountEquals(1)
    }

    /** Gives [content] a German activity context and configuration, after checking the app context is English. */
    @Composable
    @Suppress("FunctionNaming")
    private fun InAppLanguage(
        locale: Locale,
        content: @Composable () -> Unit,
    ) {
        val application = ApplicationProvider.getApplicationContext<Context>().resources.configuration
        assertEquals("en", application.locales[0].language)
        val base = LocalContext.current
        val configuration = remember { Configuration(base.resources.configuration).apply { setLocale(locale) } }
        val localized = remember { base.createConfigurationContext(configuration) }
        CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration) {
            WhiteNoiseTheme { content() }
        }
    }

    /** A kind-1063 file event of 2,048 bytes. */
    private fun fileEvent() =
        NostrEvent(
            id = "f".repeat(64),
            pubkey = "c".repeat(64),
            createdAt = 1,
            kind = 1_063,
            tags = listOf(listOf("m", "audio/ogg"), listOf("size", "2048")),
            content = "",
            sig = "0".repeat(128),
        )

    private companion object {
        /** 2,048 bytes as Android writes it in German: a decimal comma, unlike the English "2.0 kB". */
        const val GERMAN_SIZE = "2,0 kB"
    }
}
