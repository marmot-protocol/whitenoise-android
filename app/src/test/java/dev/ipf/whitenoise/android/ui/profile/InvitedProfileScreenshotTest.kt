package dev.ipf.whitenoise.android.ui.profile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.BANNER_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ConversationInvitePreview
import dev.ipf.whitenoise.android.ui.conversation.INVITE_CONTEXT_HEADER_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * The profile of someone who published a picture and a banner, opened from their invitation. The held frames show
 * initials and no banner. The accepted frame is the same open page after joining, and proves that both would show.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InvitedProfileScreenshotTest : ShotsComposeV2Test() {
    private val invited = InvitedProfileFixture(image = ::publishedImage)
    private val conversation: ConversationController = invited.conversation()

    /** Restores the process-wide image loader. */
    @After
    fun tearDown() = invited.close()

    /** An unanswered invitation in light. */
    @Test
    fun heldLight() = captureHeld(ShotsLook.Light, "light")

    /** An unanswered invitation in dark. */
    @Test
    fun heldDark() = captureHeld(ShotsLook.Dark, "dark")

    /** An unanswered invitation on a narrow right-to-left screen with large text. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun heldNarrowLargeRtl() = captureHeld(ShotsLook.LargeRtl, "narrow_large_rtl")

    /** Joining shows the picture and the banner in the profile that is already open. */
    @Test
    fun acceptedLight() {
        openProfile(ShotsLook.Light)
        assertEquals(emptySet<String>(), invited.requests.toSet())
        composeRule.runOnIdle { conversation.applyGroupState(invited.accepted()) }
        settle()
        assertEquals(setOf(PICTURE_URL, BANNER_URL), invited.requests.toSet())
        composeRule.onNodeWithTag(PROFILE_BANNER_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(PROFILE_BANNER_LOADING_TAG, useUnmergedTree = true).assertDoesNotExist()
        capture("accepted_light")
    }

    /** Records the open profile of an unanswered invitation, which asked for no image. */
    private fun captureHeld(
        look: ShotsLook,
        name: String,
    ) {
        openProfile(look)
        assertEquals(emptySet<String>(), invited.requests.toSet())
        composeRule.onNodeWithTag(PROFILE_BANNER_TAG, useUnmergedTree = true).assertDoesNotExist()
        capture("held_$name")
    }

    /** Opens the inviter's profile from the card of the invitation, as the user does. */
    private fun openProfile(look: ShotsLook) {
        composeRule.setContent {
            invited.Shell(conversation, look) { ConversationInvitePreview(invited.state, conversation) }
        }
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        settle()
        composeRule.onNodeWithTag(PROFILE_SHEET_CONTENT_TAG).assertExists()
    }

    /** Records the profile page, which has its own window. */
    private fun capture(name: String) {
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/invited_profile_$name.png")
    }

    /** Finishes the opening motion and lets image loads that already started reach the page. */
    private fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }

    /** A striped banner and a plain picture with a dot, which cannot be mistaken for initials or an empty page. */
    private fun publishedImage(url: String): ByteArray {
        val banner = url == BANNER_URL
        val bitmap = Bitmap.createBitmap(if (banner) 400 else 200, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        canvas.drawColor(if (banner) Color.rgb(20, 90, 160) else Color.rgb(200, 80, 30))
        paint.color = Color.WHITE
        if (banner) {
            for (stripe in 0 until 4) canvas.drawRect(stripe * 100f, 0f, stripe * 100f + 50f, 200f, paint)
        } else {
            canvas.drawCircle(100f, 100f, 50f, paint)
        }
        return ByteArrayOutputStream()
            .also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray()
    }
}
