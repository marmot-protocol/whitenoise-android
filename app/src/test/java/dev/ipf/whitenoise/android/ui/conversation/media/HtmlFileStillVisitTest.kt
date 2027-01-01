package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.graphics.createBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.InitialTimelineSnapshot
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.PendingHtmlStill
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.publishInitialTimelineSnapshot
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.navigation.FollowChatUpgrade
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** When a chat's cards show a stored still: after a cold start, a locked app, or an unreadable file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlFileStillVisitTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val file = reference(0).copy(mediaType = "text/html", fileName = "page.html")
    private val request = qualifiedRequest(0)
    private val account = MediaDownloadIntegrationFixture.ACCOUNT
    private val key = mediaCacheKey(account, MediaDownloadIntegrationFixture.GROUP, request.messageIdHex, 0)
    private var controller by mutableStateOf<ConversationController?>(null)

    /** False while the app is locked, or while its activity is built anew. */
    private var unlocked by mutableStateOf(true)

    /** Shows the file cards of a chat, whose first page is there. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.markConversationVisible()
        fixture.verifyHtml()
        fixture.retainNatively(0, "<h1>Day overview</h1>".toByteArray())
        val shell = MainShellStateHolder(fixture.state, SavedStateHandle())
        val chats = ChatsController(fixture.state)
        compose.setContent {
            if (unlocked) {
                shell.FollowChatUpgrade(controller, chats)
                WhiteNoiseTheme { Column { controller?.let { Cards(it) } } }
            }
        }
        openChat()
        await { cards() == 1 }
    }

    /** Closes the fixture's caches and scopes. */
    @After
    fun tearDown() {
        scope.cancel()
        fixture.close()
    }

    /** A chat that is open before the app has read its store waits for it, so its card has the still at once. */
    @Test
    fun aChatOpenBeforeTheStoreWasReadShowsTheStill() {
        save()
        compose.runOnIdle {
            controller = null
            fixture.reopenThumbnails()
            fixture.state.clearInMemoryMediaCaches()
        }
        compose.waitForIdle()
        assertNull(fixture.thumbnails.shapeOf(key))

        openChat()
        await { cards() == 1 }
        assertEquals("the still has its place when the card appears", 1, stills())
        val first = card().getBoundsInRoot()
        fixture.thumbnails.prepare()
        await { fixture.state.cachedMediaThumbnail(key) != null }
        assertEquals(first, card().getBoundsInRoot())
    }

    /** A cold index arriving after the first frame cannot grow a card recreated during that visit. */
    @Test
    fun aLateIndexKeepsTheCardPlainUntilTheNextVisit() {
        save()
        val reading = CountDownLatch(1)
        try {
            leaveChat()
            compose.runOnIdle {
                fixture.reopenThumbnails(prepareIndex = false) { reading.await(10, TimeUnit.SECONDS) }
                fixture.state.clearInMemoryMediaCaches()
            }
            openChat()
            await { cards() == 1 }
            assertEquals(0, stills())
            val plain = card().getBoundsInRoot()
            reading.countDown()
            scope.launch(Dispatchers.IO) { fixture.thumbnails.prepare() }
            await { fixture.thumbnails.shapeOf(key) != null }
            recreateCard()
            assertEquals(0, stills())
            assertEquals(plain, card().getBoundsInRoot())
        } finally {
            reading.countDown()
        }
        leaveChat()
        openChat()
        await { stills() == 1 }
    }

    /** A chat reopened before its capture is cropped stays plain until the next visit. */
    @Test
    fun aChatReopenedBeforeCroppingFinishesKeepsThePlainCard() {
        val pending =
            compose.runOnIdle {
                val chat = checkNotNull(controller)
                val source = checkNotNull(chat.displayThumbnailRequest(request.messageIdHex, 0, file))
                PendingHtmlStill(source, chat.attachmentPresentation.visit).also {
                    fixture.state.displayThumbnailWrites.pendingHtmlStills[key] = it
                }
            }
        leaveChat()
        openChat()
        await { cards() == 1 }
        assertEquals(0, stills())
        val plain = card().getBoundsInRoot()
        compose.runOnIdle {
            fixture.state.displayThumbnailWrites.pendingHtmlStills
                .remove(key, pending)
            val bitmap = createBitmap(768, 512).apply { setPixel(0, 0, Color.BLUE) }
            val bodyToken = pending.request.generation.bodyToken
            assertTrue(fixture.state.cacheMediaThumbnail(key, bitmap, HTML_STILL_EDGE_PX, bodyToken))
        }
        recreateCard()
        assertEquals(0, stills())
        assertEquals(plain, card().getBoundsInRoot())
        leaveChat()
        openChat()
        await { stills() == 1 }
    }

    /** Unlocking the app, or turning the phone, shows the same chat again, so the card stays as it was. */
    @Test
    fun unlockingTheAppIsNoNewVisit() {
        val plain = card().getBoundsInRoot()
        save()
        repeat(2) {
            compose.runOnIdle { unlocked = false }
            compose.waitForIdle()
            compose.runOnIdle { unlocked = true }
            compose.waitForIdle()
            assertEquals(plain, card().getBoundsInRoot())
            assertEquals(0, stills())
        }
        val chat = controller
        compose.runOnIdle { controller = null }
        compose.waitForIdle()
        compose.runOnIdle { controller = chat }
        await { stills() == 1 }
    }

    private fun leaveChat() {
        compose.runOnIdle { controller = null }
        compose.waitForIdle()
    }

    private fun recreateCard() {
        compose.runOnIdle { unlocked = false }
        compose.waitForIdle()
        compose.runOnIdle { unlocked = true }
        await { cards() == 1 }
    }

    /** A file whose state cannot be read keeps the still's place, and is asked for again after ever longer waits. */
    @Test
    fun anUnreadableFileIsAskedForAgainEverMoreRarely() {
        save()
        val probes = CopyOnWriteArrayList<Long>()
        fixture.onNativeSnapshot = {
            probes += SystemClock.uptimeMillis()
            if (probes.size < UNREADABLE) throw java.io.IOException("native snapshot unavailable")
        }
        val still =
            compose.runOnIdle {
                fixture.state.clearInMemoryMediaCaches()
                checkNotNull(controller).attachmentPresentation.plainHtmlCards.clear()
                HtmlFileStill(target(checkNotNull(controller)), scope)
            }
        assertNull(checkNotNull(still.frame).bitmap)
        scope.launch { still.follow() }
        await { compose.runOnIdle { still.frame?.bitmap != null } }
        val waits = probes.zipWithNext { earlier, later -> later - earlier }
        assertTrue("waits: $waits", waits[0] >= 250 && waits[1] >= 500 && waits[2] >= 1_000)
    }

    /** A reserved preview whose backing file is gone returns to the plain card. */
    @Test
    fun aMissingStillDropsItsReservedFrame() {
        save()
        val still =
            compose.runOnIdle {
                fixture.state.clearInMemoryMediaCaches()
                checkNotNull(controller).attachmentPresentation.plainHtmlCards.clear()
                HtmlFileStill(target(checkNotNull(controller)), scope)
            }
        assertNull(checkNotNull(still.frame).bitmap)
        val files = fixture.thumbnailRoot.listFiles().orEmpty()
        val preview = files.single { it.extension == "enc" }
        assertTrue(preview.delete())
        scope.launch { still.follow() }
        await { compose.runOnIdle { still.frame == null } }
        assertNull(fixture.thumbnails.shapeOf(key))
    }

    /** A derivative that is still indexed cannot keep a place when no original backs it. */
    @Test
    fun anUnbackedStillDropsItsReservedFrameBeforeReconciliation() {
        save()
        val still =
            compose.runOnIdle {
                fixture.state.clearInMemoryMediaCaches()
                checkNotNull(controller).attachmentPresentation.plainHtmlCards.clear()
                HtmlFileStill(target(checkNotNull(controller)), scope)
            }
        assertNull(checkNotNull(still.frame).bitmap)
        fixture.setNativePhase(0, AttachmentTransferStateFfi.NOT_REQUESTED)

        scope.launch { still.follow() }

        await { compose.runOnIdle { still.frame == null } }
        assertTrue(fixture.thumbnails.shapeOf(key) != null)
    }

    /** Opens the chat as the shell does, with its first page still to come. */
    private fun openChat() {
        val chat = compose.runOnIdle { fixture.groupController().also { controller = it } }
        compose.waitForIdle()
        assertEquals(0, cards())
        val record =
            projectedMediaMessage(1uL, file).copy(
                messageIdHex = request.messageIdHex,
                sourceMessageIdHex = checkNotNull(request.sourceMessageIdHex),
                groupIdHex = request.groupIdHex,
                direction = "received",
            )
        val page = TimelinePageFfi(messages = listOf(record), hasMoreBefore = false, hasMoreAfter = false)
        val opening = InitialTimelineSnapshot(ScriptedConversationTimelineSubscription(page), page)
        scope.launch {
            chat.timelineSession.runReadScope { chat.publishInitialTimelineSnapshot(account, opening) }
        }
    }

    /** The cards of the messages that [chat] has. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Cards(chat: ConversationController) =
        chat.timeline.forEach { message ->
            MediaFileBubble(
                messageIdHex = message.record.messageIdHex,
                attachmentIndex = 0,
                reference = file,
                controller = chat,
                appState = fixture.state,
                senderKey = "sender",
                senderDisplayName = "Sender",
                mine = false,
                timestampText = "9:41",
            )
        }

    /** Does what the reader does once its page has drawn, until the still is stored. */
    private fun save() {
        val picture = createBitmap(768, 512).apply { setPixel(0, 0, Color.BLUE) }
        compose.runOnIdle {
            val page = WebView(ApplicationProvider.getApplicationContext<Context>())
            HtmlFileStill(target(checkNotNull(controller)), scope) { picture }.save(page, current = { true })
        }
        await { fixture.thumbnails.shapeOf(key) != null && fixture.state.cachedMediaThumbnail(key) != null }
    }

    private fun target(chat: ConversationController): FileCardTarget {
        val message = request.messageIdHex
        return FileCardTarget(chat, message, 0, file, mine = false, "sender")
    }

    private fun card() = compose.onNodeWithTag(fileAttachmentCardTestTag(request.messageIdHex, 0))

    private fun cards() = count(fileAttachmentCardTestTag(request.messageIdHex, 0))

    private fun stills() = count(HTML_FILE_STILL_TEST_TAG)

    private fun count(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun await(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            condition()
        }

    private companion object {
        const val UNREADABLE = 4
    }
}
