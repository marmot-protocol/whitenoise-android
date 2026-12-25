package dev.ipf.whitenoise.android.ui.chats

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.Surface
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.emptyChatRowPreview
import dev.ipf.whitenoise.android.state.noChatRowActions
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * #3535: a cold start draws the pictures the device already stores on the first chat-list frame. Each scenario runs the
 * real startup with no decoded picture in memory, then mounts the real list on the rows that startup handed over. The
 * store answers nothing once startup is done, so only pictures prepared during it can appear.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ColdOpenAvatarFirstFrameCoverageTest : ShotsComposeV2Test() {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val downloads = CopyOnWriteArrayList<String>()
    private val storeReads = CopyOnWriteArrayList<List<String>>()
    private val releaseStore = CountDownLatch(1)
    private val storeAnswered = CountDownLatch(1)
    private val storeHeld = AtomicBoolean()

    /** Starts as a new process does: no decoded picture in memory. */
    @Before
    fun startWithoutDecodedPictures() = AvatarImageLoader.clear()

    /** Releases a held store read, waits for it to end, and leaves no picture or fetcher behind. */
    @After
    fun forgetPictures() {
        releaseStore.countDown()
        if (storeHeld.get()) storeAnswered.await(STORE_HOLD_SECONDS, TimeUnit.SECONDS)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** Group, contact, private and animated pictures are all on the first frame, read once and never downloaded. */
    @Test
    fun storedPicturesAreOnTheFirstFrame() {
        val frame = coldOpen(readStored = ::storedBytes)

        assertEquals(
            mapOf(GROUP to true, PEER to true, PRIVATE_PEER to true, ANIMATED_PEER to true),
            PICTURE_COLORS.mapValues { (chat, color) -> frame.shows(chat, color) },
        )
        assertFalse("the private picture replaces the public one", frame.shows(PRIVATE_PEER, PUBLIC_COLOR))
        assertEquals("all stored pictures come from one read", 1, storeReads.size)
        assertEquals(emptyList<String>(), downloads.toList())
    }

    /** A picture that is missing or damaged leaves its own row without one and does not cost the others theirs. */
    @Test
    fun unreadablePicturesDoNotAffectOtherRows() {
        val frame =
            coldOpen { reference ->
                when (reference) {
                    reference(PEER) -> null
                    reference(ANIMATED_PEER) -> storedBytes(reference).copy(bytes = byteArrayOf(1, 2, 3))
                    else -> storedBytes(reference)
                }
            }

        assertEquals(
            mapOf(GROUP to true, PEER to false, PRIVATE_PEER to true, ANIMATED_PEER to false),
            PICTURE_COLORS.mapValues { (chat, color) -> frame.shows(chat, color) },
        )
    }

    /** A store that does not answer in time delays neither startup nor the list, which draws every row without it. */
    @Test
    fun aStoreThatDoesNotAnswerLeavesTheListUsable() {
        val frame =
            coldOpen(budgetMillis = SHORT_MILLIS) {
                storeHeld.set(true)
                releaseStore.await(STORE_HOLD_SECONDS, TimeUnit.SECONDS)
                storeAnswered.countDown()
                null
            }

        assertEquals("startup asked the store", 1, storeReads.size)
        assertEquals("the first frame did not wait for the answer", 1L, storeAnswered.count)
        assertEquals(PICTURE_COLORS.keys, frame.rows.keys)
        assertFalse(frame.shows(GROUP, PICTURE_COLORS.getValue(GROUP)))
    }

    /** One rendered frame and where each chat's row sits in it. */
    private class Frame(
        val pixels: PixelMap,
        val rows: Map<String, Rect>,
    ) {
        /** Whether [chat]'s row draws a picture of [color] in its leading edge. */
        fun shows(
            chat: String,
            color: Int,
        ): Boolean {
            val row = rows.getValue(chat)
            val matches =
                (row.top.toInt() until row.bottom.toInt()).sumOf { y ->
                    (row.left.toInt() until row.left.toInt() + AVATAR_AREA_PX).count { x ->
                        isNear(pixels[x, y].toArgb(), color)
                    }
                }
            return matches >= MIN_PICTURE_PX
        }

        /** Allows for the rounding a decode and a scaled draw add to a solid colour. */
        private fun isNear(
            actual: Int,
            expected: Int,
        ): Boolean =
            abs(Color.red(actual) - Color.red(expected)) <= COLOR_TOLERANCE &&
                abs(Color.green(actual) - Color.green(expected)) <= COLOR_TOLERANCE &&
                abs(Color.blue(actual) - Color.blue(expected)) <= COLOR_TOLERANCE
    }

    /**
     * Starts the app on [readStored] and returns the list's first frame. [budgetMillis] is generous by default, because
     * these scenarios are about pictures that are ready in time and not about how fast this machine is.
     * `FirstFrameDurableAvatarsTest` covers the production budget on a test clock.
     */
    private fun coldOpen(
        budgetMillis: Long = UNHURRIED_MILLIS,
        readStored: (String) -> AvatarBytesFfi?,
    ): Frame {
        val starting = AtomicBoolean(true)
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_HEX, true, false, false, true, false)),
                emitStartupNotification = false,
                onPresentedRows = { presentedRows() },
                // Startup attaches its own fetcher, so downloads are recorded behind it, and every one fails.
                profileImageDownload = { url, _ ->
                    downloads += url
                    error("the network is blocked")
                },
                onReadAvatarAssets = { _, references ->
                    if (starting.get()) {
                        storeReads += references
                        references.mapNotNull(readStored)
                    } else {
                        emptyList()
                    }
                },
            )
        return fixture.use {
            fixture.appState.accountSwitchHandoff.firstList.avatarBudgetMillis = budgetMillis
            val picture = ContactPictureChange.Replace(contactPicturePng(PICTURE_COLORS.getValue(PRIVATE_PEER)))
            check(fixture.appState.contactPictureStore.save(ACCOUNT, peerOf(PRIVATE_PEER), "", "", picture) { true })
            AvatarImageLoader.clear()
            runBlocking { fixture.bootstrap() }
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            starting.set(false)
            firstFrame(fixture)
        }
    }

    /** Mounts the list on the rows startup handed over, with the clock stopped at its first frame. */
    private fun firstFrame(fixture: NotificationBootstrapTestFixture): Frame {
        val controller =
            ChatsController(
                appState = fixture.appState,
                initialAccountRef = ACCOUNT,
                memberSnapshotLoader = { _, _ -> awaitCancellation() },
                initialLocalSnapshot = checkNotNull(fixture.appState.consumeAccountSwitchLocalSnapshot(ACCOUNT)),
            )
        try {
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface {
                        ChatsScreen(
                            appState = fixture.appState,
                            controller = controller,
                            onOpenSettings = {},
                            onOpenGroup = { _, _, _, _ -> },
                        )
                    }
                }
            }
            val pixels = composeRule.onRoot().captureToImage().toPixelMap()
            val rows =
                PICTURE_COLORS.keys.associateWith { chat ->
                    val row = composeRule.onNodeWithTag("chat.row.$chat", useUnmergedTree = true)
                    row.fetchSemanticsNode().boundsInRoot
                }
            return Frame(pixels, rows)
        } finally {
            controller.onCleared()
        }
    }

    private companion object {
        const val ACCOUNT = "self"
        val ACCOUNT_HEX = "11".repeat(32)
        val GROUP = "a1".repeat(32)
        val PEER = "a2".repeat(32)
        val PRIVATE_PEER = "a3".repeat(32)
        val ANIMATED_PEER = "a4".repeat(32)
        const val UNHURRIED_MILLIS = 60_000L

        /** Long enough for startup to ask the store on a slow machine, far shorter than the store is held. */
        const val SHORT_MILLIS = 2_000L
        const val STORE_HOLD_SECONDS = 60L
        const val AVATAR_AREA_PX = 90
        const val MIN_PICTURE_PX = 400
        const val COLOR_TOLERANCE = 6

        /** What each chat's row must show. The animated picture shows its first frame, which is red. */
        val PICTURE_COLORS =
            mapOf(
                GROUP to 0xFF1E88E5.toInt(),
                PEER to 0xFF43A047.toInt(),
                PRIVATE_PEER to 0xFF8E24AA.toInt(),
                ANIMATED_PEER to 0xFFFF0000.toInt(),
            )

        /** The public picture of the contact who has a private one, which must never show. */
        val PUBLIC_COLOR = 0xFFFB8C00.toInt()

        /** The stored rows of one group and three direct chats, newest first. */
        fun presentedRows(): List<PresentedChatRowFfi> {
            val chats = PICTURE_COLORS.keys
            return chats.mapIndexed { index, chat -> presentedRow(chat, activity = (10 - index).toULong()) }
        }

        /** One stored chat row whose selected picture the device already holds. */
        fun presentedRow(
            chat: String,
            activity: ULong,
        ): PresentedChatRowFfi {
            val group = chat == GROUP
            val source = if (group) PresentationSourceFfi.GROUP_FALLBACK else PresentationSourceFfi.PEER_PROFILE
            val picture = SelectedAvatarFfi.RemoteImage("https://example.invalid/$chat.png", chat)
            return PresentedChatRowFfi(
                draftVersion = null,
                preview = emptyChatRowPreview(),
                actions = noChatRowActions(),
                row =
                    notificationChatListRow().copy(
                        groupIdHex = chat,
                        title = if (group) "Hikers" else "",
                        groupName = if (group) "Hikers" else "",
                        conversationKind = if (group) ChatConversationKindFfi.GROUP else ChatConversationKindFfi.DIRECT,
                        activitySortAt = activity,
                        lastMessage = null,
                    ),
                presentation =
                    ConversationPresentationFfi(
                        title = PresentationTextFfi.Literal(if (group) "Hikers" else "Contact"),
                        avatar = picture,
                        titleSource = source,
                        avatarSource = source,
                        peerId = peerOf(chat).takeUnless { group },
                        resolution = PresentationResolutionFfi.CACHED,
                    ),
                avatarAsset =
                    AvatarAssetFfi(
                        chat,
                        reference(chat),
                        AvatarAvailabilityFfi.READY,
                        AvatarAcquisitionStateFfi.IDLE,
                        1uL,
                        1_024uL,
                    ),
            )
        }

        /** The other person in the direct chat [chat]. */
        fun peerOf(chat: String): String = "b" + chat.drop(1)

        /** The name MDK stores [chat]'s picture under. */
        fun reference(chat: String): String = "stored-$chat"

        /** The picture MDK stores under [reference]. */
        fun storedBytes(reference: String): AvatarBytesFfi {
            val chat = reference.removePrefix("stored-")
            val animated = chat == ANIMATED_PEER
            val color = if (chat == PRIVATE_PEER) PUBLIC_COLOR else PICTURE_COLORS.getValue(chat)
            return AvatarBytesFfi(
                reference,
                AvatarAvailabilityFfi.READY,
                1uL,
                1_024uL,
                false,
                if (animated) twoFrameGif() else png(color),
                if (animated) "image/gif" else "image/png",
                if (animated) 1u else 64u,
                if (animated) 1u else 64u,
            )
        }

        /** A solid 64 px PNG. */
        fun png(color: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }
}
