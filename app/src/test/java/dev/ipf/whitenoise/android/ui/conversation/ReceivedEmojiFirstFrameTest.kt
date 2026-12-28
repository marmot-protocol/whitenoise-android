package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberReceivedEmoji
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberReplyReceivedEmoji
import dev.ipf.whitenoise.android.ui.conversation.reactions.LocalReactionArtworkSource
import dev.ipf.whitenoise.android.ui.conversation.reactions.rememberConversationReactionArtwork
import dev.ipf.whitenoise.android.ui.conversation.reactions.rememberReactionReceivedEmoji
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/** Received emoji already shown in the open chat are pictures in the first frame when their row returns. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ReceivedEmojiFirstFrameTest : PollMessageTestFixtures() {
    @get:Rule val rule = createComposeRule()

    private val decodes = AtomicInteger()
    private val visible = mutableStateOf(true)
    private val owner = mutableStateOf(pollController)

    /** What each composition of the observed row produced since the last [clear], in order. */
    private val frames = mutableListOf<ReceivedEmoji>()
    private var otherController: ConversationController? = null

    /** Counts picture decodes while still decoding for real, and keeps every transfer local. */
    @Before
    fun countDecodes() {
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    decodes.incrementAndGet()
                    return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                }
            },
        )
        pollState.stopAutomaticAttachmentDownloads()
    }

    /** Restores the shared decoder and stops the fixture's controllers. */
    @After
    fun close() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        closeProjectionStream()
        pollController.onCleared()
        otherController?.onCleared()
    }

    /** A returning message is recognized and drawn in its first frame, with no second tag read or decode. */
    @Test
    fun aReturningMessageShowsItsPictureInTheFirstFrame() {
        val item = emojiMessage()
        storeBytes(item.record.messageIdHex)
        render { rememberReceivedEmoji(item, owner.value, pollState) }
        val art = awaitArt()
        val tagReads = nativeReads("timelineMessages")
        assertTrue(tagReads > 0)
        assertEquals(1, decodes.get())

        leaveAndReturn()

        assertSame(art, frames.first().art[CODE])
        assertEquals(setOf(0), frames.first().attachmentIndexes)
        assertEquals(1, decodes.get())
        assertEquals(tagReads, nativeReads("timelineMessages"))
    }

    /** A quote of a message already shown starts with that message's picture, on its first and every later show. */
    @Test
    fun aQuoteSharesThePictureItsMessageAlreadyShowed() {
        val item = emojiMessage()
        storeBytes(item.record.messageIdHex)
        applyPage(requireNotNull(item.projected))
        val quoting = mutableStateOf(false)
        render {
            if (quoting.value) {
                rememberReplyReceivedEmoji(item.record.messageIdHex, owner.value, pollState)
            } else {
                rememberReceivedEmoji(item, owner.value, pollState)
            }
        }
        val art = awaitArt()

        rule.runOnIdle {
            clear()
            quoting.value = true
        }
        rule.waitForIdle()
        assertSame(art, frames.first().art[CODE])

        leaveAndReturn()
        assertSame(art, frames.first().art[CODE])
        assertEquals(1, decodes.get())
    }

    /** A returning reaction pill draws its own reaction's picture in its first frame from one read and decode. */
    @Test
    fun aReturningReactionPillShowsItsPictureInTheFirstFrame() {
        storeBytes(REACTION_ID)
        reactionAttachmentResponder = { args -> reactionEntry().takeIf { REACTION_ID in args } }
        render { rememberReactionReceivedEmoji(CODE, REACTION_ID) }
        val art = awaitArt()

        leaveAndReturn()

        assertSame(art, frames.first().art[CODE])
        assertEquals(1, decodes.get())
        assertEquals(1, nativeReads("reactionAttachment"))
    }

    /** A picture that could not be read is tried again when its row returns. */
    @Test
    fun aMissingPictureIsTriedAgainWhenItsMessageReturns() {
        val item = emojiMessage()
        render { rememberReceivedEmoji(item, owner.value, pollState) }
        awaitDefinition()
        assertTrue(frames.all { it.art.isEmpty() })

        storeBytes(item.record.messageIdHex)
        leaveAndReturn()

        assertNotNull(awaitArt())
    }

    /** Turning downloads on retries a missing picture while its message stays on screen. */
    @Test
    fun turningDownloadsOnRetriesAMissingPicture() {
        val item = emojiMessage()
        render { rememberReceivedEmoji(item, owner.value, pollState) }
        awaitDefinition()
        rule.waitForIdle()
        assertTrue(frames.all { it.art.isEmpty() })

        storeBytes(item.record.messageIdHex)
        rule.runOnIdle {
            pollState.network.hasActiveNetworkSnapshot = true
            pollState.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
            pollState.restartAutomaticAttachmentDownloads()
        }

        assertNotNull(awaitArt())
    }

    /** Another controller, as after an account or runtime change, never draws the earlier one's picture. */
    @Test
    fun aReplacementControllerNeverShowsTheEarlierPicture() {
        val item = emojiMessage()
        storeBytes(item.record.messageIdHex)
        render { rememberReceivedEmoji(item, owner.value, pollState) }
        val art = awaitArt()
        val replacement =
            ConversationController(
                appState = pollState,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                groupRosterReader = { _, _ -> authoritativeRoster() },
                clockMillis = { pollClockMillis },
            )
        otherController = replacement

        rule.runOnIdle {
            clear()
            owner.value = replacement
        }

        assertNotSame(art, awaitArt())
        assertTrue(frames.first().art.isEmpty())
        assertTrue(frames.none { it.art[CODE] === art })
        assertEquals(2, decodes.get())
    }

    /** A cache provided for one controller is not offered to another one composed inside it. */
    @Test
    fun aCacheIsReadableOnlyByItsOwnController() {
        val caches = mutableListOf<ReceivedEmojiArtCache?>()
        val stranger = ConversationController(appState = pollState, initialGroup = group())
        otherController = stranger
        rule.setContent {
            CompositionLocalProvider(emojiArtFor(pollController)) {
                caches += receivedEmojiArtCache(pollController)
                caches += receivedEmojiArtCache(stranger)
            }
        }
        rule.waitForIdle()

        assertSame(pollController, caches[0]?.owner)
        assertNull(caches[1])
    }

    /** Account, chat, message, slot and content each separate pictures, and an unnamed domain keeps none. */
    @Test
    fun everyPartOfThePictureIdentitySeparatesPictures() {
        val cache = ReceivedEmojiArtCache(pollController)
        val home = MediaTrustDomain.Conversation("personal", "chat")
        val key = EmojiArtKey(home, "message", 0, "content")
        val art = art()
        keep(cache, key, art)

        assertSame(art, cache.picture(key.copy()))
        listOf(
            key.copy(domain = MediaTrustDomain.Conversation("work", "chat")),
            key.copy(domain = MediaTrustDomain.Conversation("personal", "other chat")),
            key.copy(domain = MediaTrustDomain.PublicProfiles("personal")),
            key.copy(messageIdHex = "other message"),
            key.copy(attachmentIndex = 1),
            key.copy(plaintextSha256 = "replaced content"),
            EmojiArtKey(home, "message"),
        ).forEach { assertNull(cache.picture(it)) }

        val unnamed = key.copy(domain = MediaTrustDomain.Unique)
        keep(cache, unnamed, art)
        assertNull(cache.picture(unnamed))
    }

    /** Definitions hold only for the attachments they were matched against, and an empty read is not final. */
    @Test
    fun definitionsFollowTheirAttachmentsAndEmptyReadsAreNotKept() {
        val cache = ReceivedEmojiArtCache(pollController)
        val attachments = listOf(IndexedAttachment(0, fileReference(FILE_NAME, "image/png")))
        val key = EmojiDefinitionKey(MediaTrustDomain.Conversation("personal", "chat"), "message", attachments)
        cache.keepDefinitions(key, emptyMap())
        assertNull(cache.definitions(key))

        val defined = mapOf(0 to listOf(CODE))
        cache.keepDefinitions(key, defined)
        assertEquals(defined, cache.definitions(key))
        val replaced = attachments.map { IndexedAttachment(it.index, it.value.copy(plaintextSha256 = "d".repeat(64))) }
        assertNull(cache.definitions(key.copy(attachments = replaced)))
        assertNull(cache.definitions(key.copy(domain = MediaTrustDomain.Conversation("work", "chat"))))
        cache.keepDefinitions(key.copy(domain = MediaTrustDomain.Unique), defined)
        assertNull(cache.definitions(key.copy(domain = MediaTrustDomain.Unique)))
    }

    /** Failed loads run again, kept pictures do not, and the least recently shown leaves when pixels run out. */
    @Test
    fun picturesAreBoundedAndOnlyFoundOnesAreKept() =
        runBlocking {
            val cache = ReceivedEmojiArtCache(pollController, maxBytes = 2 * ART_BYTES)
            val keys = List(3) { EmojiArtKey(MediaTrustDomain.Conversation("personal", "chat"), "message-$it") }
            var loads = 0
            repeat(2) { assertNull(cache.pictureOrLoad(keys[0]) { null.also { loads++ } }) }
            assertEquals(2, loads)
            repeat(2) { assertNotNull(cache.pictureOrLoad(keys[0]) { art().also { loads++ } }) }
            assertEquals(3, loads)

            keep(cache, keys[1], art())
            assertNotNull(cache.picture(keys[0]))
            keep(cache, keys[2], art())

            assertNull(cache.picture(keys[1]))
            assertNotNull(cache.picture(keys[0]))
            assertNotNull(cache.picture(keys[2]))
        }

    /** The open chat's cache provider encloses both its transcript and its composer. */
    @Test
    fun theOpenChatProvidesTheCacheToItsTranscriptAndComposer() {
        val screen =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
        val provider = screen.indexOf("emojiArtFor(controller)")
        assertTrue("ConversationScreen no longer provides the picture cache", provider > 0)
        val provided = screen.kotlinBlockFrom(provider, "picture cache provider", searchForOpening = true)
        assertTrue("composer is outside the cache", "ConversationBottomBarSlot(" in provided)
        assertTrue("transcript is outside the cache", "ConversationTranscriptContent(" in provided)
    }

    /** Renders [emoji] in an open chat as a row that [visible] adds and removes, recording every composition. */
    private fun render(emoji: @Composable () -> ReceivedEmoji) {
        rule.setContent {
            CompositionLocalProvider(emojiArtFor(owner.value)) {
                val reactions = rememberConversationReactionArtwork(pollState, owner.value)
                CompositionLocalProvider(LocalReactionArtworkSource provides reactions) {
                    if (visible.value) emoji().let { shown -> synchronized(frames) { frames += shown } }
                }
            }
        }
    }

    /** Removes the row, forgets what it showed, then composes it afresh. */
    private fun leaveAndReturn() {
        rule.runOnIdle { visible.value = false }
        rule.runOnIdle {
            clear()
            visible.value = true
        }
        rule.waitForIdle()
    }

    /** Forgets the compositions recorded so far. */
    private fun clear() = synchronized(frames) { frames.clear() }

    /** Waits until the row draws its picture and returns it; idling first applies the state the test just changed. */
    private fun awaitArt(): EmojiArt {
        rule.waitForIdle()
        rule.waitUntil(DECODE_WAIT_MS) { synchronized(frames) { frames.lastOrNull()?.art?.get(CODE) != null } }
        return requireNotNull(frames.last().art[CODE])
    }

    /** Waits until the message's own tags claimed its attachment as emoji artwork. */
    private fun awaitDefinition() {
        rule.waitUntil(DECODE_WAIT_MS) { synchronized(frames) { frames.lastOrNull()?.attachmentIndexes == setOf(0) } }
    }

    /** Counts native calls named [name]. */
    private fun nativeReads(name: String): Int = recordedCalls().count { it.first == name }

    /** Keeps [art] in [cache] the way a finished load does. */
    private fun keep(
        cache: ReceivedEmojiArtCache,
        key: EmojiArtKey,
        art: EmojiArt,
    ) = runBlocking { assertSame(art, cache.pictureOrLoad(key) { art }) }

    /** A received message in the shape a chat window delivers, whose emoji tag only an exact read returns. */
    private fun emojiMessage(): TimelineMessage {
        val item =
            fileTimelineMessage(
                index = 16,
                fileName = FILE_NAME,
                caption = CODE,
                mediaType = "image/png",
                engineEchoesTags = false,
            )
        assertFalse(Nip30Emoji.hasEmojiTags(item.record.tags))
        val tagged =
            requireNotNull(item.projected).copy(
                tags = listOf(MessageTagFfi(listOf("emoji", CODE.trim(':'), "https://media.example/$FILE_NAME"))),
            )
        timelineMessagesResponder = { args ->
            val query = args.filterIsInstance<TimelineMessageQueryFfi>().single()
            val adjacent = query.beforeMessageId != null || query.afterMessageId != null
            TimelinePageFfi(if (adjacent) emptyList() else listOf(tagged), hasMoreBefore = false, hasMoreAfter = false)
        }
        return item
    }

    /** The encrypted picture the reaction [REACTION_ID] carries. */
    private fun reactionEntry() =
        AttachmentEntryFfi(
            messageIdHex = REACTION_ID,
            sourceMessageIdHex = REACTION_ID,
            sender = "07".repeat(32),
            timelineAt = 1uL,
            receivedAt = 1uL,
            sourceEpoch = 1uL,
            category = AttachmentCategoryFfi.IMAGE,
            role = AttachmentRoleFfi.SHARED,
            attachment = MediaAttachmentOutcomeFfi.Accepted(0u, fileReference(FILE_NAME, "image/png")),
        )

    /** Puts a real picture on the device as the first attachment of [messageIdHex]. */
    private fun storeBytes(messageIdHex: String) {
        val key = mediaCacheKey(ACCOUNT, group().groupIdHex, messageIdHex, 0)
        rule.runOnIdle {
            assertTrue(pollState.cacheMediaPlaintext(key, png(), AttachmentBodyFence.capture(ACCOUNT)))
        }
    }

    /** A small encoded picture. */
    private fun png(): ByteArray =
        ByteArrayOutputStream().use { output ->
            bitmap().compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }

    /** A small decoded picture of [ART_BYTES]. */
    private fun art(): EmojiArt = EmojiArt.Decoded(bitmap().asImageBitmap())

    /** A small bitmap. */
    private fun bitmap(): Bitmap = Bitmap.createBitmap(ART_EDGE, ART_EDGE, Bitmap.Config.ARGB_8888)

    /** Names and sizes shared by the cases. */
    private companion object {
        const val ACCOUNT = "personal"
        const val CODE = ":remote:"
        const val FILE_NAME = "emoji.png"
        val REACTION_ID = "ab".repeat(32)
        const val ART_EDGE = 16
        const val ART_BYTES = ART_EDGE * ART_EDGE * 4
        const val DECODE_WAIT_MS = 15_000L
    }
}
