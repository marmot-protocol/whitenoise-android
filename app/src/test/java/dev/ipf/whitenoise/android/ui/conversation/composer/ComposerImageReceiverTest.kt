package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.ClipDescription
import android.net.Uri
import android.os.Build
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** A gif, sticker or image chosen on the keyboard reaches the composer the way a pasted one does (#6437). */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerImageReceiverTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val gif: Uri = Uri.parse("content://keyboard.example/gif/1")
    private val focus = FocusRequester()
    private val editor = EditorInfo()
    private val offers = mutableListOf<ComposerImageOffer>()
    private val access = mutableListOf<String>()
    private var draft by mutableStateOf(TextFieldValue("Look at this"))
    private var takesImages by mutableStateOf(true)
    private var canReceive = true
    private var keyboardGone = false
    private lateinit var connection: InputConnection

    /** The keyboard sees that the message field takes images, and an inserted GIF is offered with its access held. */
    @Test
    fun aKeyboardGifIsOfferedToTheComposerWithItsAccessHeld() {
        showComposer()
        val declared = editor.contentMimeTypes.orEmpty().toList()
        listOf("image/gif", "image/webp", "image/png", "image/jpeg", "image/*").forEach { type ->
            assertTrue("$type is missing from $declared", type in declared)
        }

        assertTrue(insert(gif, "image/gif"))
        val offer = offers.single()
        assertEquals(listOf(gif), offer.uris)
        assertEquals("the copy has not been made yet", listOf("take"), access)
        offer.release()
        assertEquals(listOf("take", "release"), access)
        assertEquals("Look at this", draft.text)
    }

    /** While the composer takes no attachments the keyboard is told no, and the draft and the access stay untouched. */
    @Test
    fun aComposerThatTakesNoAttachmentsRefusesTheInsert() {
        showComposer()
        composeRule.runOnIdle { takesImages = false }
        composeRule.waitForIdle()
        assertFalse(insert(gif, "image/gif"))
        composeRule.runOnIdle { takesImages = true }
        composeRule.waitForIdle()
        canReceive = false
        assertFalse(insert(gif, "image/gif"))

        assertTrue(offers.isEmpty())
        assertTrue(access.isEmpty())
        assertEquals("Look at this", draft.text)
    }

    /** Content that is not an image, access that is already gone and a closed connection are all refused. */
    @Test
    fun otherContentAndWithdrawnAccessAreRefused() {
        showComposer()
        assertFalse(insert(gif, "video/mp4"))
        assertFalse(insert(gif, "image/gif", withdrawn = true))
        composeRule.runOnIdle { connection.closeConnection() }
        assertFalse(insert(gif, "image/gif"))
        assertTrue(offers.isEmpty())
    }

    /** The exact type goes with the offer and a wildcard does not. A keyboard that is gone cannot fail the release. */
    @Test
    fun theOfferNamesTheExactTypeAndSurvivesAFailedRelease() {
        showComposer()
        assertTrue(insert(gif, "image/gif"))
        assertTrue(insert(gif, "image/*"))
        assertEquals(listOf("image/gif", null), offers.map { it.declaredMime })
        keyboardGone = true
        offers.first().release()
        assertEquals(listOf("take", "take"), access)
    }

    /** An insert without a grant, such as a public image, is taken without asking for or handing back any access. */
    @Test
    fun anInsertWithoutAGrantNeedsNoAccess() {
        showComposer()
        assertTrue(insert(gif, "image/png", flags = 0))
        offers.single().release()
        assertTrue(access.isEmpty())
    }

    /** Shows the real message field and keeps the connection and editor details it gives the keyboard. */
    private fun showComposer() {
        composeRule.setContent {
            WhiteNoiseTheme {
                InterceptPlatformTextInput(
                    interceptor = { request, _ ->
                        connection = request.createInputConnection(editor)
                        awaitCancellation()
                    },
                ) {
                    ComposerPill(
                        actionColors = accountActionColors(appState = null),
                        textFieldValue = draft,
                        composerFocus = focus,
                        emojiPickerOpen = false,
                        onValueChange = { draft = it },
                        onEmojiPickerToggle = {},
                        onAttachmentsToggle = {},
                        attachmentSheetOpen = false,
                        onPickFromGallery = null,
                        onPickDocument = null,
                        onPasteImages = if (takesImages) ({ offers += it }) else null,
                        canReceiveContent = { canReceive },
                    )
                }
            }
        }
        composeRule.runOnIdle { focus.requestFocus() }
        composeRule.waitUntil(5_000) { ::connection.isInitialized }
    }

    /** Inserts [uri] as a keyboard does, on the main thread. */
    private fun insert(
        uri: Uri,
        mimeType: String,
        flags: Int = InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
        withdrawn: Boolean = false,
    ): Boolean {
        val content = InputContentInfo(uri, ClipDescription("GIF", arrayOf(mimeType)), null).withAccess(withdrawn)
        return composeRule.runOnIdle { connection.commitContent(content, flags, null) }
    }

    /** Attaches the token of a keyboard's grant. Taking a [withdrawn] one fails as the platform's does. */
    private fun InputContentInfo.withAccess(withdrawn: Boolean): InputContentInfo {
        val name = if (Build.VERSION.SDK_INT >= 33) "com.android.internal.inputmethod" else "com.android.internal.view"
        val token = Class.forName("$name.IInputContentUriToken")
        val recorder =
            Proxy.newProxyInstance(token.classLoader, arrayOf(token)) { _, method, _ ->
                if (withdrawn || keyboardGone) throw SecurityException("withdrawn")
                access += method.name
                null
            }
        InputContentInfo::class.java
            .getDeclaredMethod("setUriToken", token)
            .apply { isAccessible = true }
            .invoke(this, recorder)
        return this
    }
}
