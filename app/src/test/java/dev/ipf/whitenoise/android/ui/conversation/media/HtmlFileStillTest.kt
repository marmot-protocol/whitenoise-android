package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.applyRetentionSweepOutcomes
import dev.ipf.whitenoise.android.state.clearDecryptedAttachmentCopies
import dev.ipf.whitenoise.android.state.evictAttachmentBodies
import dev.ipf.whitenoise.android.state.evictAttachmentCopies
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.reconcileDisplayThumbnails
import dev.ipf.whitenoise.android.state.removeMediaDiskCacheTags
import dev.ipf.whitenoise.android.state.removeMessageDisplayThumbnails
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.navigation.FollowChatUpgrade
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The still on an HTML file's real card, over a real controller and a real encrypted store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlFileStillTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val file = reference(0).copy(mediaType = "text/html", fileName = "page.html")
    private val secondFile = reference(1).copy(mediaType = "text/html", fileName = "another.html")
    private val messageId = qualifiedRequest(0).messageIdHex
    private var showAnother by mutableStateOf(false)
    private var visible by mutableStateOf(true)

    /** False while the chat closes, when its content is still on the screen. */
    private var open by mutableStateOf(true)
    private var content by mutableStateOf<(@Composable () -> Unit)?>(null)

    /** Shows a downloaded HTML file in the visible conversation. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.markConversationVisible()
        fixture.verifyHtml()
        fixture.retainNatively(0, "<h1>Day overview</h1>".toByteArray())
        controller = chat()
        val shell = MainShellStateHolder(fixture.state, SavedStateHandle())
        val chats = ChatsController(fixture.state)
        compose.setContent {
            shell.FollowChatUpgrade(controller.takeIf { open }, chats)
            WhiteNoiseTheme {
                if (visible) {
                    Column {
                        Card()
                        if (showAnother) Card(1)
                    }
                } else {
                    content?.invoke()
                }
            }
        }
        compose.waitForIdle()
    }

    /** Closes the fixture's caches and scopes. */
    @After
    fun tearDown() {
        scope.cancel()
        fixture.close()
    }

    /** A file nobody opened has today's card. */
    @Test
    fun anUnopenedFileHasThePlainCard() {
        assertPlain()
        assertFalse(stored())
        assertFalse(controller.hasStoredStill(messageId, 0))
    }

    /**
     * Opening a file moves nothing in the chat that is open. The next time, its card looks like a photo from the first
     * frame on: the page, then the name and time on one line. The whole card is one button that announces the type.
     */
    @Test
    fun anOpenedFileLooksLikeAPhotoTheNextTime() {
        val plain = card().getBoundsInRoot()
        save()
        await(::stored)
        assertTrue(controller.hasStoredStill(messageId, 0))
        settle()
        assertPlain()
        hide()
        compose.runOnIdle { visible = true }
        compose.waitForIdle()
        assertPlain()
        assertEquals(plain, card().getBoundsInRoot())

        reopenChat()
        awaitStill()

        card().assertHasClickAction()
        card().assertContentDescriptionContains("Text")
        assertTrue(compose.onAllNodesWithText("Text", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        val picture = still().getBoundsInRoot()
        val name = compose.onNodeWithText("page.html", useUnmergedTree = true).getBoundsInRoot()
        val time = compose.onNodeWithText(TIME, useUnmergedTree = true).getBoundsInRoot()
        assertTrue("the name is below the still", name.top >= picture.bottom)
        assertTrue("the time is on the name's line", time.top >= name.top && time.bottom <= name.bottom)
        assertTrue("the time is after the name", time.left >= name.right)
        assertTrue("the picture has a photo's shape", picture.bottom - picture.top < picture.right - picture.left)
    }

    /** After a restart, a short page's card has its height from the first frame on, before the still is read. */
    @Test
    fun aLowStillHasItsPlaceBeforeItIsRead() = assertArrivesWithoutMoving(LOW_STILL)

    /** As [aLowStillHasItsPlaceBeforeItIsRead], for a page that fills its still. */
    @Test
    fun aHighStillHasItsPlaceBeforeItIsRead() = assertArrivesWithoutMoving(HTML_STILL_ASPECT) { highPicture() }

    /** The cold read retries an unavailable native snapshot without losing the stored shape. */
    @Test
    fun aTransientRetentionFailureKeepsTheReservedStill() {
        save()
        await(::stored)
        val probes = AtomicInteger()
        val retry = CountDownLatch(1)
        hide()
        val still =
            compose.runOnIdle {
                fixture.state.clearInMemoryMediaCaches()
                HtmlFileStill(target(chat()), scope).also { assertNull(checkNotNull(it.frame).bitmap) }
            }
        fixture.onNativeSnapshot = {
            if (probes.incrementAndGet() == 1) throw java.io.IOException("native snapshot unavailable")
            retry.await(10, TimeUnit.SECONDS)
        }
        try {
            scope.launch { still.follow() }
            await { probes.get() >= 2 }
            val waiting = compose.runOnIdle { checkNotNull(still.frame) }
            assertNull(waiting.bitmap)
            retry.countDown()
            await { compose.runOnIdle { still.frame?.bitmap != null } }
            assertEquals(waiting.aspect, compose.runOnIdle { checkNotNull(still.frame).aspect }, 0.001f)
        } finally {
            retry.countDown()
            fixture.onNativeSnapshot = {}
        }
    }

    /** Manage Storage removes the chosen still while another attachment in the chat stays visible. */
    @Test
    fun removeFromManageStorageHidesOnlyTheChosenStill() =
        assertExplicitRemoval {
            val selected = listOf(firstStoredAttachment())
            fixture.state.evictAttachmentCopies(MediaDownloadIntegrationFixture.ACCOUNT, selected)
        }

    /** Cleanup journal replay reaches a mounted card too, even when Manage Storage never saw that card. */
    @Test
    fun replayingExplicitRemovalHidesOnlyTheChosenStill() =
        assertExplicitRemoval {
            val file = firstStoredAttachment()
            val removal =
                AttachmentBodyRemovalFfi(
                    file.groupIdHex,
                    file.messageIdHex,
                    file.sourceMessageIdHex,
                    0u,
                    AttachmentBodyRemovalStateFfi.REMOVED,
                )
            fixture.state.evictAttachmentBodies(MediaDownloadIntegrationFixture.ACCOUNT, listOf(removal)) { true }
        }

    /** A foreground snapshot can find an explicit removal whose cleanup event the chat missed. */
    @Test
    fun reconcilingAnExplicitRemovalHidesOnlyTheChosenStill() =
        assertExplicitRemoval {
            fixture.setNativePhase(0, AttachmentTransferStateFfi.REMOVED)
            fixture.state.reconcileDisplayThumbnails()
        }

    /** A still stored without its shape would move the chat, so its card stays plain. */
    @Test
    fun aStillWithoutItsShapeDoesNotMoveTheChat() {
        val plain = card().getBoundsInRoot()
        save()
        await(::stored)
        dropShape()
        val reading = restart()
        assertPlain()
        reading.countDown()
        settle()
        assertPlain()
        assertEquals(plain, card().getBoundsInRoot())
    }

    /** Cleaning up old files leaves the card on screen as it is, like a photo. Clear cache takes the still off. */
    @Test
    fun aCleanedUpFileKeepsItsStillOnScreen() {
        assertStaysAfterCleaning(AttachmentTransferStateFfi.CLEANED_BY_SETTING)
        scope.launch { fixture.state.clearDecryptedAttachmentCopies() }
        awaitPlain()
    }

    /** As [aCleanedUpFileKeepsItsStillOnScreen], for a file the device no longer has. Deleting its message ends it. */
    @Test
    fun aFileThatIsGoneKeepsItsStillUntilItsMessageIsDeleted() {
        assertStaysAfterCleaning(AttachmentTransferStateFfi.NOT_REQUESTED)
        val (account, group) = MediaDownloadIntegrationFixture.ACCOUNT to MediaDownloadIntegrationFixture.GROUP
        scope.launch { fixture.state.removeMessageDisplayThumbnails(account, group, messageId) }
        awaitPlain()
    }

    /** A still whose file can be downloaded again shows a photo's control for that, without moving. */
    @Test
    fun aStillOffersTheDownloadWithoutMoving() {
        val downloads = AtomicInteger()
        var state by mutableStateOf(AttachmentTransferState.Available)
        hide()
        val target = target(controller)
        compose.runOnIdle {
            content = {
                val policy = FileCardPolicyState(untrustedSenderBlocked = false, retainedPolicyBlockReason = null)
                val transfer = target.tileTransfer(state, null, AttachmentCancellationState.None, false, policy)
                HtmlStillContent(
                    HtmlStillFrame(picture()),
                    target,
                    HtmlStillFooter(TIME, null, null),
                    transfer,
                    textInset = 12.dp,
                ) { downloads.incrementAndGet() }
            }
        }
        compose.waitForIdle()
        val buttons = compose.onAllNodes(hasClickAction())
        buttons.assertCountEquals(0)
        val before = still().getBoundsInRoot()

        state = AttachmentTransferState.Cancelled
        compose.waitForIdle()

        assertEquals(before, still().getBoundsInRoot())
        buttons.assertCountEquals(1)[0].performClick()
        assertEquals(1, downloads.get())
    }

    /** A page of one colour, a page that fails to draw and a file that is gone, even meanwhile, leave a plain card. */
    @Test
    fun nothingToShowKeepsThePlainCard() {
        finishSaving { save(still = { picture().apply { eraseColor(Color.WHITE) } }) }
        finishSaving { save(still = { null }) }
        finishSaving { save(current = { false }) }
        var current = true
        finishSaving {
            save(
                still = {
                    current = false
                    picture()
                },
                current = { current },
            )
        }
        assertFalse(stored())
        assertPlain()
    }

    /** The reader always gets its page back, and is not asked for one when the card needs no still. */
    @Test
    fun theReaderNeverWaitsLongerThanTheCopy() {
        val back = AtomicInteger()
        save(still = { null }, copied = { back.incrementAndGet() })
        await { back.get() == 1 }
        save(current = { false }, copied = { back.incrementAndGet() })
        await { back.get() == 2 }
        assertNotNull(saver())
        save(copied = { back.incrementAndGet() })
        await { back.get() == 3 && stored() }
        assertNull("there is a still", saver())
        save(copied = { back.incrementAndGet() })
        await { back.get() == 4 }
    }

    /** An account switch while the reader is open saves nothing for either account. */
    @Test
    fun anAccountSwitchSavesNothing() {
        compose.runOnIdle { fixture.activateAccount(OTHER_ACCOUNT) }
        finishSaving { save() }
        assertFalse(stored())
        assertNull(fixture.thumbnails.shapeOf(key(OTHER_ACCOUNT)))
        assertPlain()
    }

    /**
     * A chat that is opened again before it has closed keeps its controller and maybe its content. Its cards change as
     * in any other chat that is opened again, but not while it closes.
     */
    @Test
    fun aChatOpenedAgainWhileItClosesShowsTheStill() {
        save()
        await(::stored)
        compose.runOnIdle { open = false }
        settle()
        assertPlain()
        compose.runOnIdle { open = true }
        awaitStill()
    }

    /** The same when the content is gone, but the controller is not. */
    @Test
    fun aRetainedChatShowsTheStillTheNextTime() {
        save()
        await(::stored)
        compose.runOnIdle { open = false }
        hide()
        compose.runOnIdle {
            visible = true
            open = true
        }
        awaitStill()
    }

    /** A capture that has pixels but is waiting for its write still appears on a quick reopen. */
    @Test
    fun aChatReopenedBeforeTheWriteShowsTheStill() {
        val permit = fixture.state.displayThumbnailWrites.permit
        assertTrue(permit.tryAcquire())
        try {
            save()
            await {
                compose.runOnIdle {
                    fixture.state.displayThumbnailWrites.pendingHtmlStills[key()]
                        ?.bitmap != null
                }
            }
            assertFalse(stored())
            assertPlain()
            compose.runOnIdle { open = false }
            hide()
            compose.runOnIdle {
                visible = true
                open = true
            }
            await { shown().fetchSemanticsNodes().isNotEmpty() }
            assertFalse(stored())
        } finally {
            permit.release()
        }
        val bounds = still().getBoundsInRoot()
        await(::stored)
        assertEquals(bounds, still().getBoundsInRoot())
    }

    /** A switch while the page is being copied saves nothing either, for the account that was left or the new one. */
    @Test
    fun anAccountSwitchDuringTheCopySavesNothing() {
        val copies = AtomicInteger()
        finishSaving {
            save(
                still = {
                    fixture.activateAccount(OTHER_ACCOUNT)
                    picture()
                },
                copied = { copies.incrementAndGet() },
            )
        }
        assertEquals(1, copies.get())
        assertFalse(stored())
        assertNull(fixture.thumbnails.shapeOf(key(OTHER_ACCOUNT)))
        assertNull(compose.runOnIdle { fixture.state.cachedMediaThumbnail(key()) })
        assertNull(compose.runOnIdle { fixture.state.cachedMediaThumbnail(key(OTHER_ACCOUNT)) })
        assertPlain()
    }

    /** After an account switch no card shows a still of the account that was left, and none is read back. */
    @Test
    fun anAccountSwitchHidesTheStill() {
        showStill()
        compose.runOnIdle {
            fixture.activateAccount(OTHER_ACCOUNT)
            fixture.state.clearInMemoryMediaCaches()
        }
        awaitPlain()
        reopenChat()
        settle()
        assertPlain()
        assertNull(compose.runOnIdle { fixture.state.cachedMediaThumbnail(key()) })
    }

    /** Clear cache takes the still off the visible card. */
    @Test
    fun clearCacheRemovesTheStill() {
        showStill()
        scope.launch { fixture.state.clearDecryptedAttachmentCopies() }
        awaitPlain()
        assertFalse(stored())
    }

    /** A disappearing message takes its still with it, off the visible card and out of the store. */
    @Test
    fun aDisappearingMessageRemovesTheStill() {
        showStill()
        val expired =
            RetentionSweepGroupOutcomeFfi(
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                status = RetentionSweepStatusFfi.PRUNED,
                prunedMessages = 1uL,
                secretsDeleted = 0uL,
                mediaCiphertextSha256 = listOf(file.ciphertextSha256),
                failureKind = null,
            )
        scope.launch {
            fixture.state.applyRetentionSweepOutcomes(MediaDownloadIntegrationFixture.ACCOUNT, listOf(expired), null)
        }
        awaitPlain()
        assertFalse(stored())
        reopenChat()
        settle()
        assertPlain()
    }

    /** Removing the message, and chat removal by the file's own tag, delete the still with the file. */
    @Test
    fun messageAndChatRemovalRemoveTheStill() {
        showStill()
        val (account, group) = MediaDownloadIntegrationFixture.ACCOUNT to MediaDownloadIntegrationFixture.GROUP
        scope.launch { fixture.state.removeMessageDisplayThumbnails(account, group, messageId) }
        await { !stored() }
        awaitPlain()

        showStill()
        runBlocking(Dispatchers.IO) { fixture.state.removeMediaDiskCacheTags(setOf(file.ciphertextSha256)) }
        awaitPlain()
        assertFalse(stored())
    }

    /** Shows [picture] as after a restart, and holds its bytes back until the card without them was measured. */
    private fun assertArrivesWithoutMoving(
        aspect: Float,
        picture: () -> Bitmap = ::picture,
    ) {
        save(still = picture)
        await(::stored)
        val reading = restart()
        val (place, card) = still().getBoundsInRoot() to card().getBoundsInRoot()
        assertNull(compose.runOnIdle { fixture.state.cachedMediaThumbnail(key()) })
        assertEquals(aspect, (place.right - place.left) / (place.bottom - place.top), 0.05f)

        reading.countDown()
        await { fixture.state.cachedMediaThumbnail(key()) != null }
        settle()

        assertEquals(place, still().getBoundsInRoot())
        assertEquals(card, card().getBoundsInRoot())
    }

    /** Removes the first of two displayed files through a production cleanup entry point. */
    private fun assertExplicitRemoval(remove: suspend () -> Unit) {
        fixture.retainNatively(1, "<h1>Another page</h1>".toByteArray())
        save()
        save(index = 1)
        await { stored() && fixture.thumbnails.shapeOf(key(index = 1)) != null }
        reopenChat()
        compose.runOnIdle { showAnother = true }
        await { shown().fetchSemanticsNodes().size == 2 }
        val kept = compose.onNodeWithTag(fileAttachmentCardTestTag(qualifiedRequest(1).messageIdHex, 0))
        val remaining = kept.getBoundsInRoot()
        scope.launch { remove() }
        await { shown().fetchSemanticsNodes().size == 1 && !stored() }
        assertTrue(fixture.thumbnails.shapeOf(key(index = 1)) != null)
        assertEquals(remaining.bottom - remaining.top, kept.getBoundsInRoot().let { it.bottom - it.top })
    }

    /** The native storage row for the first file. */
    private fun firstStoredAttachment() =
        StoredAttachment(
            MediaDownloadIntegrationFixture.GROUP,
            messageId,
            checkNotNull(qualifiedRequest(0).sourceMessageIdHex),
            attachmentIndex = 0,
            bytes = 24,
            mediaType = "text/html",
            receivedAtSeconds = 1,
        )

    /** Runs the app's own check of the store once MDK says the file is in [phase]. */
    private fun assertStaysAfterCleaning(phase: AttachmentTransferStateFfi) {
        showStill()
        val before = still().getBoundsInRoot() to card().getBoundsInRoot()
        fixture.setNativePhase(0, phase)
        scope.launch { fixture.state.reconcileDisplayThumbnails() }
        await { !stored() }
        compose.runOnIdle { fixture.state.removeMediaMemoryCacheEntry(key()) }
        settle()
        assertEquals(before, still().getBoundsInRoot() to card().getBoundsInRoot())
    }

    /** Starts the app again on the same store. It reads no still until the result is counted down. */
    private fun restart(): CountDownLatch {
        val reading = CountDownLatch(1)
        hide()
        compose.runOnIdle {
            fixture.reopenThumbnails { reading.await(10, TimeUnit.SECONDS) }
            fixture.state.clearInMemoryMediaCaches()
            controller = chat()
            visible = true
        }
        compose.waitForIdle()
        return reading
    }

    /** Stores the still again as the app did before it kept shapes. */
    private fun dropShape() {
        val disk = fixture.openThumbnailDisk()
        val slot = "${key()}:display-thumbnail-v1:$HTML_STILL_EDGE_PX"
        disk.put(slot, checkNotNull(disk.get(slot)), disk.capturePublicationToken(), file.ciphertextSha256)
    }

    /** The chat with its one file. A still is only stored for a message that has reached the relays. */
    private fun chat() =
        fixture.groupController().also { chat ->
            listOf(file, secondFile).forEachIndexed { index, reference ->
                val request = qualifiedRequest(index)
                applyProjection(
                    chat,
                    projectedMediaMessage((index + 1).toULong(), reference).copy(
                        messageIdHex = request.messageIdHex,
                        sourceMessageIdHex = checkNotNull(request.sourceMessageIdHex),
                        groupIdHex = request.groupIdHex,
                        direction = "received",
                    ),
                )
            }
        }

    /** The production card, with a time so its last row can be found. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Card(index: Int = 0) =
        MediaFileBubble(
            messageIdHex = qualifiedRequest(index).messageIdHex,
            attachmentIndex = 0,
            reference = if (index == 0) file else secondFile,
            controller = controller,
            appState = fixture.state,
            senderKey = "sender",
            senderDisplayName = "Sender",
            mine = false,
            timestampText = TIME,
        )

    /** Does what the reader does once its page has drawn, where [still] is what the screen shows of it. */
    private fun save(
        still: () -> Bitmap? = ::picture,
        current: () -> Boolean = { true },
        copied: () -> Unit = {},
        index: Int = 0,
    ) = compose.runOnIdle {
        val page = WebView(ApplicationProvider.getApplicationContext<Context>())
        HtmlFileStill(target(controller, index), scope) { still() }.save(page, current, copied)
    }

    private fun target(
        chat: ConversationController,
        index: Int = 0,
    ) = FileCardTarget(
        chat,
        qualifiedRequest(index).messageIdHex,
        0,
        if (index == 0) file else secondFile,
        mine = false,
        "sender",
    )

    /** What the reader is given for the file now, or null when it need not wait for a still. */
    private fun saver() = compose.runOnIdle { HtmlFileStill(target(controller), scope) { null }.saver { true } }

    /** Opens the file, leaves the chat and comes back to its still. */
    private fun showStill() {
        save()
        await(::stored)
        reopenChat()
        awaitStill()
    }

    private fun hide() {
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
    }

    /** A chat that is opened again has a new controller. */
    private fun reopenChat() {
        hide()
        compose.runOnIdle {
            controller = chat()
            visible = true
        }
        compose.waitForIdle()
    }

    private fun card() = compose.onNodeWithTag(fileAttachmentCardTestTag(messageId, 0))

    private fun still() = compose.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)

    /** A red page with a blue part on its first line. */
    private fun picture() =
        createBitmap(768, 512).apply {
            eraseColor(Color.RED)
            setPixel(0, 0, Color.BLUE)
        }

    /** A page with content down to its lower edge. */
    private fun highPicture() =
        createBitmap(768, (768 / HTML_STILL_ASPECT).toInt()).apply {
            eraseColor(Color.RED)
            for (y in 0 until height) setPixel(y, y, Color.BLUE)
        }

    private fun key(
        account: String = MediaDownloadIntegrationFixture.ACCOUNT,
        index: Int = 0,
    ) = mediaCacheKey(account, MediaDownloadIntegrationFixture.GROUP, qualifiedRequest(index).messageIdHex, 0)

    private fun stored() = fixture.thumbnails.shapeOf(key()) != null

    private fun shown() = compose.onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)

    private fun assertPlain() = assertTrue(shown().fetchSemanticsNodes().isEmpty())

    private fun awaitStill() = await { shown().fetchSemanticsNodes().isNotEmpty() && stored() }

    private fun awaitPlain() = await { shown().fetchSemanticsNodes().isEmpty() }

    /** The copy starts any publication job before leaving its scope. Wait for both before checking for absence. */
    private fun finishSaving(action: () -> Unit) {
        val copies = scope.coroutineContext.job
        val mutations = fixture.state.mutationsScope.coroutineContext.job
        val existing = mutations.children.toSet()
        action()
        await { copies.children.none() && mutations.children.all { it in existing } }
    }

    /** Gives work off the main thread time to be wrong. */
    private fun settle() {
        repeat(10) {
            Thread.sleep(50)
            compose.waitForIdle()
        }
    }

    private fun await(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            condition()
        }

    private companion object {
        const val TIME = "9:41"
        const val OTHER_ACCOUNT = "another-synthetic-account"

        /** The shape of the lowest still, which [picture] gives: all it shows is on its first line. */
        const val LOW_STILL = 5f
    }
}
