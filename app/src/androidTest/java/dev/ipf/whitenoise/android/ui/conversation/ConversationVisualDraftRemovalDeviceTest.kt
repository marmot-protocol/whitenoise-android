package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Clicks the actual composer removal control and reopens its shelf against a held draft write. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationVisualDraftRemovalDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val accountRef = "visual-removal-fixture-${UUID.randomUUID()}"
    private var opening by mutableIntStateOf(0)
    private val restored = AtomicReference<Pair<Int, Long>?>()

    @Test
    fun removedPhotoStaysOffTheReopenedShelfWhileItsDraftWriteIsPending() {
        val group = conversationTimelineTestGroup()
        val attachment = nativeAttachment(UUID.randomUUID().toString(), "fixture.png", "image/png", photoBytes())
        val gateway =
            DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, CAPTION, null, listOf(attachment), 1L, 1L))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings))
        val app = rule.runOnUiThread { createDraftRestoreTestApp(rule.activity, repository, accountRef) }
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        try {
            renderShelf(app, controller)
            rule.waitUntil(WAIT_MS) { restored.get()?.first == 0 }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertIsDisplayed()
            rule.runOnIdle {
                gateway.beforeSave = {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS)) { "fixture draft write was never released" }
                }
            }
            rule.onNodeWithTag("conversation.composer.remove.target", useUnmergedTree = true).performClick()
            assertTrue("draft write did not start", entered.await(WAIT_MS, TimeUnit.MILLISECONDS))

            rule.runOnIdle { opening = 1 }
            rule.waitUntil(WAIT_MS) { restored.get()?.first == 1 }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertDoesNotExist()
            assertEquals(listOf(attachment), gateway.current?.mediaAttachments)

            val pendingRevision = checkNotNull(restored.get()).second
            release.countDown()
            rule.waitUntil(WAIT_MS) { (restored.get()?.second ?: -1L) > pendingRevision }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertDoesNotExist()
            assertTrue(requireNotNull(gateway.current).mediaAttachments.isEmpty())
            assertEquals(CAPTION, gateway.current?.content)
        } finally {
            release.countDown()
            try {
                rule.runOnUiThread { opening = CLOSED }
                rule.waitForIdle()
            } finally {
                runBlocking { withTimeout(WAIT_MS) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() } }
                draftPresentationFile(rule.activity, attachment, createDirectory = false)?.delete()
            }
        }
    }

    /** Each opening composes the shelf against a new owner and the same app-owned draft repository. */
    private fun renderShelf(
        app: WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        rule.setContent {
            val currentOpening = opening
            if (currentOpening == CLOSED) return@setContent
            key(currentOpening) {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val messages = PhotoEditorMessages("", "", "", "")
                val owner =
                    remember { ConversationMediaDraftState(app, controller, context, scope, messages) }
                var slots by remember { mutableStateOf(emptyList<PendingMediaSlot>()) }
                val revision = app.nativeComposerCleanupRevision(accountRef, controller.group.groupIdHex)
                LaunchedEffect(owner, revision) {
                    owner.updateInputs(slots, emptyList(), accountRef)
                    val shelf = owner.restorePersistedAttachments() ?: return@LaunchedEffect
                    slots = shelf.mediaSlots
                    owner.updateInputs(slots, emptyList(), accountRef)
                    restored.set(currentOpening to revision)
                }
                WhiteNoiseTheme {
                    Surface {
                        ComposerAttachmentShelf(
                            mediaSlots = slots,
                            documentUris = emptyList(),
                            prepared = owner.preparedPreviews(),
                            onPreview = {},
                            onRemoveMedia = { slot ->
                                owner.releasePreparedPhoto(slot)
                                slots = slots.filterNot { it.id == slot.id }
                            },
                            onRemoveDocument = {},
                        )
                    }
                }
            }
        }
    }

    /** Provides real Android image and FileProvider input without touching the user's photos. */
    private fun photoBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val CAPTION = "Disposable draft caption"
        const val ATTACHMENT_TAG = "conversation.composer.attachment.0"
        const val CLOSED = -1
        const val WAIT_MS = 5_000L
    }
}
