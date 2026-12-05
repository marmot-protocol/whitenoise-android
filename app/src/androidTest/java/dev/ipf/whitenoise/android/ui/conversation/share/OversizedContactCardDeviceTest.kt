package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises real Android text layout and the import handoff with a vCard at the byte limit. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class OversizedContactCardDeviceTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Scrolling retains the bounded card and Add exposes the complete source through FileProvider. */
    @Test
    fun scrollsAcrossOversizedContactAndHandsOffOriginal() {
        val activity = composeRule.activity
        val folder = File(activity.cacheDir, "shared_media").apply { mkdirs() }
        val file = File.createTempFile("oversized-contact-", ".vcf", folder)
        val bytes = cardAtByteLimit()
        try {
            file.writeBytes(bytes)
            val contact = requireNotNull(validatedReceivedVCard(file))
            val uri = fileProviderUri(activity, file)
            var addIntent: Intent? = null
            mountTimeline(contact) { addIntent = addReceivedContactIntent(uri, contact) }
            val list = composeRule.onNodeWithTag("contact-conversation")
            val started = SystemClock.elapsedRealtime()
            list.performScrollToIndex(CONTACT_ROW)
            composeRule.onNodeWithText(displayName).assertIsDisplayed()
            Log.i("OversizedContactDevice", "1 MiB contact displayed in ${SystemClock.elapsedRealtime() - started} ms")
            list.performScrollToIndex(0)
            composeRule.onNodeWithText("Message 0").assertIsDisplayed()
            list.performScrollToIndex(CONTACT_ROW)
            composeRule.onNodeWithContentDescription(activity.getString(R.string.contact_add)).performClick()
            val intent = composeRule.runOnIdle { requireNotNull(addIntent) }
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(uri, intent.data)
            assertEquals(VCARD_MIME_TYPE, intent.type)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertNull(intent.extras)
            val imported = requireNotNull(activity.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertArrayEquals(bytes, imported)
        } finally {
            file.delete()
        }
    }

    /** Puts the real contact card far enough down a list to recompose as the user scrolls. */
    private fun mountTimeline(
        contact: SharedContact,
        onAdd: () -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                LazyColumn(Modifier.fillMaxSize().testTag("contact-conversation")) {
                    items(60) { index ->
                        if (index == CONTACT_ROW) {
                            ContactMessageBubble(
                                contact = contact,
                                busy = false,
                                error = null,
                                onView = {},
                                onAdd = onAdd,
                                onSave = {},
                            )
                        } else {
                            Text("Message $index", Modifier.heightIn(min = 48.dp))
                        }
                    }
                }
            }
        }
    }

    /** Fills a single name field while keeping the complete payload within the real parser's limit. */
    private fun cardAtByteLimit(): ByteArray {
        val prefix = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:$displayName"
        val suffix = "\r\nEND:VCARD\r\n"
        return (prefix + "a".repeat(MAX_VCARD_BYTES - prefix.length - suffix.length) + suffix).toByteArray()
    }

    private companion object {
        const val CONTACT_ROW = 30
        val displayName = "A".repeat(256)
    }
}
