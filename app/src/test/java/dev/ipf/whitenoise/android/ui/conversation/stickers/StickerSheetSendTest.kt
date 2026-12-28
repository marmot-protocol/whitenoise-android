package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.StickerAssetFfi
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.state.StickerKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** The sticker sheet hands the picked sticker over and closes, without waiting for the send (#5939). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerSheetSendTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The send never reports back here, as while another action holds the commit lock, and the sheet still closes. */
    @Test
    fun tappingAStickerSendsItOnceAndClosesTheSheet() {
        val state =
            appState(
                native { name, _ ->
                    when (name) {
                        "stickerPacks" -> listOf(PACK)
                        "fetchStickerAsset" -> StickerAssetFfi(STICKER, png())
                        else -> throw UnsupportedOperationException("Unused native test call: $name")
                    }
                },
            )
        val controller = runBlocking { controller(state) }
        val sent = mutableListOf<StickerFfi>()
        var open by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                if (open) StickerSheet(controller, state, onSend = { sent += it }, onDismiss = { open = false })
            }
        }
        composeRule.waitUntil(LOAD_TIMEOUT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            controller.stickerAssets.cached(StickerKey.from(STICKER)) != null
        }

        composeRule.onNode(hasClickAction() and hasAnyAncestor(hasTestTag("sticker.grid"))).performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(STICKER), sent)
        composeRule.onNodeWithTag("sticker.sheet").assertDoesNotExist()
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 15_000L
        val COORDINATE = "30031:${"cd".repeat(32)}:cats"
        val STICKER =
            StickerFfi(
                COORDINATE,
                "wave",
                "https://example.invalid/wave.png",
                "ab".repeat(32),
                "image/png",
                null,
                null,
                null,
                null,
            )
        val PACK =
            StickerPackFfi(
                COORDINATE,
                "cd".repeat(32),
                "cats",
                "ef".repeat(32),
                1uL,
                "Cats",
                null,
                null,
                listOf(STICKER),
                null,
                true,
            )

        /** A small opaque picture for the only sticker. */
        fun png(): ByteArray =
            ByteArrayOutputStream().use { out ->
                val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(-1) }
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
    }
}
