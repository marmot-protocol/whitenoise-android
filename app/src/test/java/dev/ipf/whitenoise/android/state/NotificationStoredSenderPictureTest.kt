package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.toBitmap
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
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val ACCOUNT_REF = "account-a"
private const val GROUP_ID = "group-a"

/** A known receiver row without a selected MDK asset for legacy notification picture fixtures. */
internal fun directNotificationRow(group: String = GROUP_ID) =
    notificationChatListRow().copy(groupIdHex = group, conversationKind = ChatConversationKindFfi.DIRECT)

/**
 * #6081: a direct chat's notification draws its sender from the picture MDK stores for the chat and contacts no
 * picture host while that copy exists. Runs the whole typed-update path: first post, prewarm and late refresh.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FirstPostRecordingNotificationManager::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationStoredSenderPictureTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val downloads = CopyOnWriteArrayList<String>()

    /** Starts every scenario with notifications allowed, no fixture card and a cold avatar cache. */
    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        reset()
    }

    /** Leaves no card, decoded picture or fetcher behind for the next scenario. */
    @After
    fun tearDown() = reset()

    /** With a stored copy, both picture slots show it and the published address is never downloaded. */
    @Test
    fun storedPictureFillsBothSlotsWithoutADownload() =
        runBlocking {
            withNotification(ready(), storedBytes = png(Color.GREEN)) {
                awaitSenderPixel(Color.GREEN)
                settle()
                val card = checkNotNull(liveCard())
                assertEquals(Color.GREEN, senderPixel(card))
                assertEquals(Color.GREEN, identityPixel(card))
                assertEquals("no picture host is contacted", emptyList<String>(), downloads.toList())
            }
        }

    /** A slow name cannot discard a known receiver row that arrived before the shared deadline. */
    @Test
    fun timedOutTextKeepsTheReceiversKnownPicture() =
        runBlocking {
            val release = CountDownLatch(1)
            val events = CopyOnWriteArrayList<NotificationFirstPostTimingEvent>()
            NotificationBootstrapTestFixture(
                context = context,
                isDm = true,
                senderPictureUrl = PICTURE_URL,
                chatListRows = listOf(directNotificationRow()),
                keepFirstPostContentDeadline = true,
                delayFirstNotificationDispatchAfterRuntimeStart = true,
                notificationFirstPostTimingObserver = events::add,
                onDisplayName = { call, _ ->
                    if (call == 1) release.await(5, TimeUnit.SECONDS)
                    "Alice"
                },
            ).use { fixture ->
                try {
                    fixture.bootstrap()
                    seedPicture(PICTURE_URL, Color.MAGENTA)
                    fixture.releaseNotificationDispatch()
                    fixture.awaitNotificationPosted()
                    val event = events.single { it.stage == NotificationFirstPostTimingStage.ContentComplete }
                    assertEquals("timeout_fallback", event.outcome)
                    val first = FirstPostRecordingNotificationManager.posts.first()
                    assertEquals(Color.MAGENTA, senderPixel(first))
                    assertEquals(Color.MAGENTA, identityPixel(first))
                } finally {
                    release.countDown()
                }
            }
        }

    /** A public preview may already have decoded this URL while a different account was open. */
    @Test
    fun inactiveAccountsHeldPictureNeverUsesThePublicCache() = checkWarmCache(held())

    /** Losing the presented row while the membership row is readable must also fail closed. */
    @Test
    fun unknownSelectionNeverUsesThePublicCache() = checkWarmCache(null)

    /** A warm receiver-owned asset wins on the first write, even if another account cached the same reference. */
    @Test
    fun inactiveAccountsStoredPictureAppearsOnTheFirstWrite() =
        runBlocking {
            withNotification(ready(), storedBytes = null, warmCache = true) {
                val first = FirstPostRecordingNotificationManager.posts.first()
                assertEquals(Color.GREEN, senderPixel(first))
                assertEquals(Color.GREEN, identityPixel(first))
                assertEquals(emptyList<String>(), downloads.toList())
            }
        }

    /** Check every platform write so a late correction cannot hide a first-post leak. */
    private fun checkWarmCache(selection: AvatarAssetFfi?) =
        runBlocking {
            withNotification(selection, storedBytes = null, warmCache = true) {
                settle()
                val posts = FirstPostRecordingNotificationManager.posts
                check(posts.isNotEmpty())
                for (card in posts) {
                    for (color in listOf(Color.MAGENTA, Color.BLUE, Color.GREEN)) {
                        assertNotEquals("sender", color, senderPixel(card))
                        assertNotEquals("conversation", color, identityPixel(card))
                    }
                }
                assertEquals(emptyList<String>(), downloads.toList())
            }
        }

    /** A held picture must stay under the native policy in the late notification refresh. */
    @Test
    fun heldPictureDoesNotContactTheHost() =
        runBlocking {
            withNotification(held(), storedBytes = null) {
                settle()
                assertEquals(emptyList<String>(), downloads.toList())
            }
        }

    /** A failed read of the selected asset must not start a parallel URL acquisition. */
    @Test
    fun unreadableStoredPictureKeepsThePlaceholder() =
        runBlocking {
            withNotification(ready(), storedBytes = null) {
                settle()
                assertEquals(emptyList<String>(), downloads.toList())
            }
        }

    /**
     * MDK can still deliver a message of a chat the user left, until the group commits their leave. Its card shows
     * initials and contacts no picture host, for the sender or the chat (#6279).
     */
    @Test
    fun aLeftChatContactsNoPictureHost() = assertNoPictureHost(SelfMembershipFfi.LEFT)

    /** A late message of a chat the user was removed from gets the same card. */
    @Test
    fun aChatTheUserWasRemovedFromContactsNoPictureHost() = assertNoPictureHost(SelfMembershipFfi.REMOVED)

    /** Checks the card of a message that arrives while the account's membership of the chat is [membership]. */
    private fun assertNoPictureHost(membership: SelfMembershipFfi) =
        runBlocking {
            withNotification(held(), storedBytes = null, membership = membership) {
                settle()
                assertEquals(emptyList<String>(), downloads.toList())
                assertNotEquals(Color.MAGENTA, senderPixel(checkNotNull(liveCard())))
            }
        }

    /** Without the chat's row its membership is unknown, so no picture host is contacted either. */
    @Test
    fun anUnreadableChatContactsNoPictureHost() =
        runBlocking {
            withNotification(held(), storedBytes = null, membership = null) {
                settle()
                assertEquals(emptyList<String>(), downloads.toList())
            }
        }

    /**
     * Posts the fixture's direct message, whose chat row selects [asset] and whose store returns [storedBytes]. The
     * row reports [membership], or MDK holds no row for the chat when it is null.
     */
    private suspend fun withNotification(
        asset: AvatarAssetFfi?,
        storedBytes: ByteArray?,
        membership: SelfMembershipFfi? = SelfMembershipFfi.MEMBER,
        warmCache: Boolean = false,
        block: suspend () -> Unit,
    ) {
        val published = png(Color.MAGENTA)
        lateinit var peer: String
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                isDm = true,
                senderPictureUrl = PICTURE_URL,
                delayFirstNotificationDispatchAfterRuntimeStart = warmCache,
                accounts =
                    if (warmCache) {
                        listOf(
                            StateRecords.accountSummary("account-b", "other"),
                            StateRecords.accountSummary(ACCOUNT_REF, "self"),
                        )
                    } else {
                        emptyList()
                    },
                onPresentedRows = { account ->
                    val selected = if (account == ACCOUNT_REF) asset else ready()
                    listOfNotNull(selected?.let { membership?.let { directRow(selected, peer, it) } })
                },
                onChatListRow = { _, _ -> membership?.let { directRow(asset ?: ready(), peer, it).row } },
                onReadAvatarAssets = { _, _ -> listOfNotNull(storedBytes?.let(::storedPayload)) },
                profileImageDownload = { url, _ ->
                    downloads += url
                    published
                },
            )
        peer = fixture.update.sender.accountIdHex
        fixture.use {
            it.bootstrap()
            if (warmCache) {
                assertEquals("account-b", it.appState.activeAccountRef)
                check(it.appState.chatsController == null)
                seedPicture(PICTURE_URL, Color.MAGENTA)
                seedPicture(checkNotNull(ready().cacheKey("account-b")), Color.BLUE)
                seedPicture(checkNotNull(ready().cacheKey(ACCOUNT_REF)), Color.GREEN)
                it.releaseNotificationDispatch()
            }
            it.awaitNotificationPosted()
            block()
        }
    }

    /** Give each decoded source a distinct color. */
    private fun seedPicture(
        key: String,
        color: Int,
    ) {
        val image = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        AvatarImageLoader.putCached(key, image.asImageBitmap())
    }

    /** MDK's presented direct chat with [peer], drawn from [asset], in which the account has [membership]. */
    private fun directRow(
        asset: AvatarAssetFfi,
        peer: String,
        membership: SelfMembershipFfi,
    ) = PresentedChatRowFfi(
        null,
        emptyChatRowPreview(),
        noChatRowActions(),
        notificationChatListRow().copy(
            groupIdHex = GROUP_ID,
            groupName = "",
            title = "",
            conversationKind = ChatConversationKindFfi.DIRECT,
            selfMembership = membership,
        ),
        ConversationPresentationFfi(
            title = PresentationTextFfi.Literal("Alice"),
            avatar = SelectedAvatarFfi.RemoteImage(PICTURE_URL, asset.target),
            titleSource = PresentationSourceFfi.PEER_PROFILE,
            avatarSource = PresentationSourceFfi.PEER_PROFILE,
            peerId = peer,
            resolution = PresentationResolutionFfi.CACHED,
        ),
        asset,
    )

    /** A picture MDK stores. */
    private fun ready() =
        AvatarAssetFfi(
            "peer-picture",
            REFERENCE,
            AvatarAvailabilityFfi.READY,
            AvatarAcquisitionStateFfi.IDLE,
            1uL,
            64uL,
        )

    /** A picture MDK declines to download, so it stores nothing. */
    private fun held() =
        AvatarAssetFfi(
            "peer-picture",
            null,
            AvatarAvailabilityFfi.MISSING,
            AvatarAcquisitionStateFfi.HELD_FOR_POLICY,
            1uL,
            0uL,
        )

    /** MDK's stored bytes for [ready]. */
    private fun storedPayload(bytes: ByteArray) =
        AvatarBytesFfi(
            reference = REFERENCE,
            availability = AvatarAvailabilityFfi.READY,
            contentRevision = 1uL,
            byteCount = bytes.size.toULong(),
            deferred = false,
            bytes = bytes,
            mediaType = "image/png",
            width = PICTURE_PX.toUInt(),
            height = PICTURE_PX.toUInt(),
        )

    /** A solid PNG whose [color] tells which source a card drew. */
    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }

    /** Waits until the live card's sender shows [color]. */
    private suspend fun awaitSenderPixel(color: Int) {
        withTimeout(WAIT_MS) {
            while (liveCard()?.let(::senderPixel) != color) pump()
        }
    }

    /** Pumps long enough for a wrongly started download or rewrite to show up. */
    private suspend fun settle() {
        val until = System.currentTimeMillis() + SETTLE_MS
        while (System.currentTimeMillis() < until) pump()
    }

    /** Advances Robolectric's main looper by one step. */
    private suspend fun pump() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
        delay(1L)
    }

    /** The fixture conversation's live card. */
    private fun liveCard(): Notification? {
        val key = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)
        return context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.tag == key.tag && it.id == key.id }
            ?.notification
    }

    /** The card's conversation picture colour. */
    private fun identityPixel(card: Notification): Int? =
        card
            .getLargeIcon()
            ?.loadDrawable(context)
            ?.toBitmap()
            ?.getPixel(0, 0)

    /** The colour of the picture on the card's last message row, or null while it has none. */
    private fun senderPixel(card: Notification): Int? =
        NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card)
            ?.messages
            ?.last()
            ?.person
            ?.icon
            ?.loadDrawable(context)
            ?.toBitmap()
            ?.getPixel(0, 0)

    /** Clears the fixture card, decoded pictures, fetcher and recorded downloads. */
    private fun reset() {
        val key = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)
        context.getSystemService(NotificationManager::class.java).cancel(key.tag, key.id)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        FirstPostRecordingNotificationManager.posts.clear()
        downloads.clear()
    }

    private companion object {
        const val PICTURE_URL = "https://profiles.example/alice.png"
        const val REFERENCE = "stored-peer-picture"
        const val PICTURE_PX = 16
        const val WAIT_MS = 30_000L
        const val SETTLE_MS = 500L
    }
}
