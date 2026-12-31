package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Color
import android.os.Looper
import android.webkit.WebView
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.cachePersistedThumbnail
import dev.ipf.whitenoise.android.state.clearDecryptedAttachmentCopies
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.displayThumbnailRequestCurrent
import dev.ipf.whitenoise.android.state.evictAttachmentCopies
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A chat that opens between the clearing of memory and of the store must not bring a removed still back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlFileStillClearTest {
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val file = reference(0).copy(mediaType = "text/html", fileName = "page.html")
    private val request = qualifiedRequest(0)
    private val account = MediaDownloadIntegrationFixture.ACCOUNT
    private val key = mediaCacheKey(account, MediaDownloadIntegrationFixture.GROUP, request.messageIdHex, 0)

    /** Opens a chat with one HTML file, whose still is in memory and in the store. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.markConversationVisible()
        fixture.verifyHtml()
        fixture.retainNatively(0, "<h1>Day overview</h1>".toByteArray())
        controller = fixture.groupController()
        applyProjection(
            controller,
            projectedMediaMessage(1uL, file).copy(
                messageIdHex = request.messageIdHex,
                sourceMessageIdHex = checkNotNull(request.sourceMessageIdHex),
                groupIdHex = request.groupIdHex,
                direction = "received",
            ),
        )
        val picture = createBitmap(768, 512).apply { setPixel(0, 0, Color.BLUE) }
        val page = WebView(ApplicationProvider.getApplicationContext<Context>())
        HtmlFileStill(target(), scope) { picture }.save(page, current = { true })
        await { stored() && inMemory() != null }
    }

    /** Closes the fixture's caches and scopes. */
    @After
    fun tearDown() {
        scope.cancel()
        fixture.close()
    }

    /** Clear cache in Manage storage. */
    @Test
    fun clearCacheLetsNoStillBackIntoMemory() = assertStaysRemoved { fixture.state.clearDecryptedAttachmentCopies() }

    /** The same for files that were chosen in Manage storage. */
    @Test
    fun removingAChosenFileLetsNoStillBackIntoMemory() = assertStaysRemoved(::removeChosenFile)

    /** A write queued for a different file survives selective storage cleanup. */
    @Test
    fun removingOneFileKeepsTheOtherFilesPendingStill() = assertOtherStillFinishes(::removeChosenFile)

    /** A copied frame can finish writing after the chat's old controller is disposed. */
    @Test
    fun closingTheChatKeepsTheCopiedStill() = assertOtherStillFinishes { controller.onCleared() }

    private fun assertOtherStillFinishes(whileQueued: suspend () -> Unit) {
        val other = reference(1).copy(mediaType = "text/html", fileName = "another.html")
        val source = qualifiedRequest(1)
        val otherKey = mediaCacheKey(account, source.groupIdHex, source.messageIdHex, 0)
        fixture.retainNatively(1, "<h1>Another page</h1>".toByteArray())
        applyProjection(
            controller,
            projectedMediaMessage(2uL, other).copy(
                messageIdHex = source.messageIdHex,
                sourceMessageIdHex = checkNotNull(source.sourceMessageIdHex),
                groupIdHex = source.groupIdHex,
                direction = "received",
            ),
        )
        val next = FileCardTarget(controller, source.messageIdHex, 0, other, mine = false, "sender")
        val permit = fixture.state.displayThumbnailWrites.permit
        assertTrue(permit.tryAcquire())
        try {
            val picture = createBitmap(768, 512).apply { setPixel(0, 0, Color.BLUE) }
            val page = WebView(ApplicationProvider.getApplicationContext<Context>())
            HtmlFileStill(next, scope) { picture }.save(page, current = { true })
            await {
                fixture.state.displayThumbnailWrites.pendingHtmlStills[otherKey]
                    ?.bitmap != null
            }
            val action = scope.launch { whileQueued() }
            await { action.isCompleted }
            assertNull(fixture.thumbnails.shapeOf(otherKey))
        } finally {
            permit.release()
        }
        await { fixture.thumbnails.shapeOf(otherKey) != null }
        val reopened = next.copy(controller = fixture.groupController())
        assertNotNull(HtmlFileStill(reopened, scope).frame)
    }

    private suspend fun removeChosenFile() {
        val chosen =
            StoredAttachment(
                request.groupIdHex,
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                attachmentIndex = 0,
                bytes = 24,
                mediaType = "text/html",
                receivedAtSeconds = 1,
            )
        fixture.state.evictAttachmentCopies(account, listOf(chosen))
    }

    /** Runs [remove], and reads the still back as an opening chat does right after memory has let go of it. */
    private fun assertStaysRemoved(remove: suspend () -> Unit) {
        var opened = false
        scope.launch(Dispatchers.Unconfined) {
            fixture.state.mediaThumbnailRevision
                .drop(1)
                .first()
            assertNull(inMemory())
            assertTrue("the store still has it", stored())
            opened = true
            warm()
        }
        // Started from the looper, so that the chat above opens at the very moment memory lets go of the still.
        val removal = scope.launch(Dispatchers.Main) { remove() }
        await { removal.isCompleted }

        assertTrue(opened)
        assertFalse(stored())
        assertNull("the still is not back in memory", inMemory())
        assertNull("a card that appears now is plain", HtmlFileStill(target(), scope).frame)
        assertNotNull("later requests are answered again", currentRequest())
    }

    /** What the warm-up of an opening chat does with a stored still. */
    private fun warm() {
        val request = checkNotNull(controller.displayThumbnailRequest(request.messageIdHex, 0, file))
        val still =
            runBlocking(Dispatchers.IO) {
                fixture.state.displayThumbnails.read(request.source, 0, request.generation)
            }
        if (still != null && fixture.state.displayThumbnailRequestCurrent(request)) {
            controller.cachePersistedThumbnail(this.request.messageIdHex, 0, still, request)
        }
    }

    private fun currentRequest() =
        controller
            .displayThumbnailRequest(request.messageIdHex, 0, file)
            ?.takeIf(fixture.state::displayThumbnailRequestCurrent)

    private fun target() = FileCardTarget(controller, request.messageIdHex, 0, file, mine = false, "sender")

    private fun stored() = fixture.thumbnails.shapeOf(key) != null

    private fun inMemory() = fixture.state.cachedMediaThumbnail(key)

    /** Runs the main thread until [condition] holds. */
    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
