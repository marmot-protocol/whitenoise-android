package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Clicks the actual composer removal control and reopens its shelf against a held draft write. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationVisualDraftRemovalDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val accountRef = "visual-removal-fixture-${UUID.randomUUID()}"
    private var opening by mutableIntStateOf(0)
    private val restored = AtomicReference<Pair<Int, Long>?>()
    private val removeClicks = AtomicInteger()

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
            // The failing runs tapped while the new window was still in an IME insets transition; tap once it settled.
            rule.waitUntil(WINDOW_SETTLE_MS) { rule.runOnUiThread { windowSettled() } }
            rule.runOnIdle {
                gateway.beforeSave = {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS)) { "fixture draft write was never released" }
                }
            }
            rule.onNodeWithTag("conversation.composer.remove.target", useUnmergedTree = true).performClick()
            // Polling through the rule keeps the UI clock running; a blocked latch wait would stall it.
            rule.waitUntil(WAIT_MS) { removeClicks.get() == 1 }
            rule.waitUntil(WRITE_START_MS) { entered.count == 0L }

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

    @Test
    fun preparedPhotoEditorOpensWhileDraftRestorationIsWaiting() {
        IsolatedMediaDecoder.install(rule.activity)
        val group = conversationTimelineTestGroup()
        val gateway = DraftRestoreRemovalGateway(null)
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings))
        val app = rule.runOnUiThread { createDraftRestoreTestApp(rule.activity, repository, accountRef) }
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        val editorJob = SupervisorJob()
        val scope = CoroutineScope(editorJob + Dispatchers.Main.immediate)
        val messages = PhotoEditorMessages("", "", "", "")
        val owner = rule.runOnUiThread { ConversationMediaDraftState(app, controller, rule.activity, scope, messages) }
        val source = File.createTempFile("draft-editor-", ".png", rule.activity.cacheDir)
        val slot = PendingMediaSlot("draft-editor", Uri.fromFile(source))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            source.writeBytes(photoBytes())
            rule.runOnUiThread {
                owner.updateInputs(listOf(slot), emptyList(), accountRef)
                owner.prepareMissingAttachments()
            }
            runBlocking {
                withTimeout(PHOTO_PREPARATION_MS) {
                    requireNotNull(app.mutationsScope.coroutineContext[Job]).children.toList().forEach { it.join() }
                }
            }
            rule.runOnUiThread {
                assertTrue("fixture did not prepare an editable photo", slot.id in owner.backedPhotos)
            }

            gateway.beforeReadReturns = {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "fixture draft read was never released" }
            }
            val restoration = scope.launch { owner.restorePersistedAttachments() }
            assertTrue("draft restoration did not enter the gateway", entered.await(WAIT_MS, TimeUnit.MILLISECONDS))

            rule.runOnUiThread {
                owner.openEditor(slot)
                assertFalse("loading an editor is not an attachment write", slot.id in owner.preparingSlotIds)
            }
            rule.waitUntil(WAIT_MS) { rule.runOnUiThread { owner.activeEditor?.slot?.id == slot.id } }
            assertFalse(restoration.isCompleted)
            release.countDown()
            runBlocking { withTimeout(WAIT_MS) { restoration.join() } }
        } finally {
            release.countDown()
            try {
                runBlocking { withTimeout(WAIT_MS) { editorJob.cancelAndJoin() } }
                rule.runOnUiThread {
                    owner.releasePreparedPhoto(slot)
                    owner.dispose()
                }
                runBlocking { finishFixtureMutations(app) }
            } finally {
                source.delete()
            }
        }
    }

    private suspend fun finishFixtureMutations(app: WhiteNoiseAppState) {
        val mutations = requireNotNull(app.mutationsScope.coroutineContext[Job])
        try {
            withTimeout(WAIT_MS) { mutations.children.toList().forEach { it.join() } }
        } finally {
            withTimeout(WAIT_MS) { mutations.cancelAndJoin() }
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
                                removeClicks.incrementAndGet()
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

    /** The activity window has input focus and no IME is showing over it. */
    private fun windowSettled(): Boolean {
        val insets = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
        return rule.activity.hasWindowFocus() && insets?.isVisible(WindowInsetsCompat.Type.ime()) != true
    }

    /** Provides real Android image and FileProvider input without touching the user's photos. */
    private fun photoBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.BLUE)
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
        const val PHOTO_PREPARATION_MS = 20_000L
        const val WINDOW_SETTLE_MS = 10_000L

        /** The write runs on the shared mutation scope and IO; a loaded emulator can take seconds to reach it. */
        const val WRITE_START_MS = 20_000L
    }
}
