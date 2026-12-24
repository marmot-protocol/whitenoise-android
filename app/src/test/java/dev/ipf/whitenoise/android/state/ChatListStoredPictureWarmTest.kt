package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import android.os.PowerManager
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy
import dev.ipf.whitenoise.android.media.PersistentDisplayAvatars
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

/** #6081: a chat list update decodes stored contact pictures so the next notification's first card can draw them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChatListStoredPictureWarmTest {
    private val storeReads = CopyOnWriteArrayList<String>()
    private val hostContacts = CopyOnWriteArrayList<String>()
    private var picturePx = 64
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ChatsController

    /**
     * Starts as a restarted app does: MDK stores the pictures and no decoded one is in memory. One pixel copy runs on
     * the test thread first. Saving several decoded pictures to disk makes that copy on several threads, and
     * Robolectric aborts the JVM when they all load its buffer classes at once.
     */
    @Before
    fun setUp() {
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        pixel.copyPixelsToBuffer(ByteBuffer.allocate(pixel.byteCount))
        AvatarImageLoader.clear()
        fixture = ZeroFetchGuardFixtures.newFixture()
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            references.map(::storedBytes)
        }
        fixture.onRequestAvatarAssets = { _, targets -> hostContacts += targets }
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            hostContacts += url
            solidPng()
        }
        controller = ChatsController(fixture.state, account(), memberSnapshotLoader = { _, _ -> emptyList() })
    }

    /** Stops the running pass and drops every process-wide picture. */
    @After
    fun tearDown() {
        batterySaver(false)
        val mirrors = fixture.state.runtimeMirrors
        mirrors.blocks.stop()
        mirrors.trustedFetch.stop()
        controller.onCleared()
        fixture.close()
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** The stored copy is ready for the first card after one update, without contacting any host. */
    @Test
    fun aStoredPictureIsReadyForTheNextNotificationWithoutNetwork() {
        val row = directRow("stored")
        assertNull(row.readyStoredAvatarBitmap(account()))

        update(row)

        assertEquals(Color.GREEN, row.readyStoredAvatarBitmap(account())?.getPixel(0, 0))
        assertEquals(listOf("stored"), storeReads.toList())
        assertEquals(emptyList<String>(), hostContacts.toList())

        update(row)
        assertEquals("a decoded picture is not read again", listOf("stored"), storeReads.toList())
    }

    /** Every eligible row is decoded, up to the number of rows the chat list warms. */
    @Test
    fun warmingStopsAtTheRowLimit() {
        val rows = listOf(directRow("first"), directRow("second"), directRow("third"))

        update(*rows.toTypedArray(), limit = 2)

        assertNotNull(rows[0].readyStoredAvatarBitmap(account()))
        assertNotNull(rows[1].readyStoredAvatarBitmap(account()))
        assertNull(rows[2].readyStoredAvatarBitmap(account()))
        assertEquals(listOf("first", "second"), storeReads.toList())
    }

    /**
     * The first rows' 512 px pictures stay in the shared 16 MB cache, although a full list of them would not fit, and
     * the top row is the last of them to go when other pictures arrive.
     */
    @Test
    fun largePicturesNeverEvictTheTopRows() {
        picturePx = 512
        val rows = List(24) { directRow("row-$it") }

        update(*rows.toTypedArray())

        rows.take(8).forEach { assertNotNull(it.readyStoredAvatarBitmap(account())) }
        assertEquals(List(8) { "row-$it" }, storeReads.toList())

        update(*rows.toTypedArray())
        repeat(12) { index ->
            val other = Bitmap.createBitmap(picturePx, picturePx, Bitmap.Config.ARGB_8888)
            AvatarImageLoader.putCached("https://cdn.example.invalid/other-$index.png", other.asImageBitmap())
        }
        assertNull("the cache did overflow", rows[7].readyStoredAvatarBitmap(account()))
        assertNotNull(rows[0].readyStoredAvatarBitmap(account()))
    }

    /** A picture whose memory copy is gone comes back from the app's own disk copy, without asking MDK again. */
    @Test
    fun aDiskCopyIsRestoredWithoutAStoreRead() {
        installDisplayAvatarKey()
        val row = directRow("on-disk")
        update(row)
        val diskKey = checkNotNull(row.displayAvatarKey(account(), checkNotNull(row.selectedAvatarAsset)))
        awaitMain { fixture.state.displayAvatars.hasEntry(diskKey) }
        AvatarImageLoader.clear()
        assertNull(row.readyStoredAvatarBitmap(account()))

        update(row)

        assertEquals(Color.GREEN, row.readyStoredAvatarBitmap(account())?.getPixel(0, 0))
        assertEquals(listOf("on-disk"), storeReads.toList())
    }

    /** A network recovery discards the running read, so the same pass reads the picture again. */
    @Test
    fun aReadRetiredByANetworkRecoveryIsRetried() {
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            if (storeReads.size == 1) AvatarLoadRecovery.onNetworkRestored()
            references.map(::storedBytes)
        }
        val row = directRow("retired")

        update(row)

        assertNotNull(row.readyStoredAvatarBitmap(account()))
        assertEquals(listOf("retired", "retired"), storeReads.toList())
    }

    /** One failed store read does not rule the picture out: the next list update reads it again. */
    @Test
    fun aFailedStoreReadIsRetriedOnTheNextListUpdate() {
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            check(storeReads.size > 1) { "store busy" }
            references.map(::storedBytes)
        }
        val row = directRow("busy")

        update(row)
        assertNull(row.readyStoredAvatarBitmap(account()))
        update(row)

        assertNotNull(row.readyStoredAvatarBitmap(account()))
    }

    /** A copy MDK can never return is read three times, however often the list updates, until the controller resets. */
    @Test
    fun anUnreadableCopyIsNotReadOnEveryListUpdate() {
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            emptyList()
        }
        repeat(5) { update(directRow("gone")) }
        assertEquals(List(3) { "gone" }, storeReads.toList())

        controller.photoThumbnailWarm.clear()
        update(directRow("gone"))
        assertEquals(List(4) { "gone" }, storeReads.toList())
    }

    /** A list naming other pictures ends the running pass, even when all of its own are already in memory. */
    @Test
    fun aChangedListCancelsTheOldPass() {
        val ready = directRow("ready")
        update(ready)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            entered.countDown()
            check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            references.map(::storedBytes)
        }
        controller.warmVisibleChatListMedia(listOf(directRow("old-1"), directRow("old-2")), avatarWarmLimit = 2)
        awaitMain { entered.count == 0L }
        val oldPass = checkNotNull(controller.photoThumbnailWarm.storedPictures.job)

        controller.warmVisibleChatListMedia(listOf(ready), avatarWarmLimit = 1)
        release.countDown()
        awaitMain { oldPass.isCompleted }

        assertTrue(oldPass.isCancelled)
        assertEquals(listOf("ready", "old-1"), storeReads.toList())
    }

    /** Battery Saver defers the pass like every other speculative picture load; the next update after it catches up. */
    @Test
    fun batterySaverDefersThePass() {
        val row = directRow("saver")
        batterySaver(true)
        update(row)
        assertEquals(emptyList<String>(), storeReads.toList())

        batterySaver(false)
        update(row)
        assertNotNull(row.readyStoredAvatarBitmap(account()))
    }

    /** A blocked contact, a pending invite and a picture on hold are left alone. */
    @Test
    fun blockedPendingAndHeldPicturesAreNotRead() {
        val pending = directRow("pending").let { it.copy(group = it.group.copy(pendingConfirmation = true)) }
        val held = directRow(null)
        update(pending, held)

        ZeroFetchGuardFixtures.installBlockedSender(fixture.state)
        update(directRow("blocked"))

        assertEquals(emptyList<String>(), storeReads.toList())
        assertEquals(emptyList<String>(), hostContacts.toList())
    }

    /** App Lock held back the last list update, so opening it prepares the pictures without another update. */
    @Test
    fun openingAppLockStartsThePassTheLockHeldBack() {
        val row = directRow("locked")
        showChats(row)
        lockApp()
        update(row)
        assertEquals("nothing is read while App Lock shows", emptyList<String>(), storeReads.toList())

        unlockApp()
        awaitPass()

        assertNotNull(row.readyStoredAvatarBitmap(account()))
        assertEquals(listOf("locked"), storeReads.toList())
        assertEquals(emptyList<String>(), hostContacts.toList())
    }

    /** The last list update landed before the block list, so its first load prepares the pictures. */
    @Test
    fun theFirstBlockListStartsThePassItHeldBack() {
        val row = directRow("early")
        showChats(row)
        val blocks = fixture.state.runtimeMirrors.blocks
        blocks.stop()
        update(row)
        assertEquals("nothing is read before the block list loads", emptyList<String>(), storeReads.toList())

        loadBlockList()
        awaitPass()

        assertNotNull(row.readyStoredAvatarBitmap(account()))
        assertEquals(listOf("early"), storeReads.toList())
        assertEquals(emptyList<String>(), hostContacts.toList())
    }

    /** A first block list that names the contact, or arrives behind App Lock or Battery Saver, reads nothing. */
    @Test
    fun theFirstBlockListKeepsEveryOtherGuard() {
        showChats(directRow("guarded"))
        loadBlockList(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))
        awaitPass()
        assertEquals("blocked contact", emptyList<String>(), storeReads.toList())

        batterySaver(true)
        loadBlockList()
        awaitPass()
        assertEquals("Battery Saver", emptyList<String>(), storeReads.toList())
        batterySaver(false)

        lockApp()
        loadBlockList()
        awaitPass()
        assertEquals("App Lock", emptyList<String>(), storeReads.toList())

        unlockApp()
        awaitPass()
        assertEquals("nothing is held back any more", listOf("guarded"), storeReads.toList())
    }

    /** A list update, the first block list and an unlock during one pass share it, and none reaches further rows. */
    @Test
    fun triggersThatFireTogetherShareOnePass() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onReadAvatarAssets = { references ->
            storeReads += references
            entered.countDown()
            check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            references.map(::storedBytes)
        }
        val rows = List(23) { directRow(null) } + directRow("last-warmed") + directRow("too-far")
        showChats(*rows.toTypedArray())
        lockApp()
        unlockApp()
        awaitMain { entered.count == 0L }
        val pass = checkNotNull(controller.photoThumbnailWarm.storedPictures.job)

        loadBlockList()
        controller.warmVisibleChatListMedia(rows, avatarWarmLimit = 24)
        fixture.state.resumeForegroundWorkAfterAppLock()
        assertSame(pass, controller.photoThumbnailWarm.storedPictures.job)
        release.countDown()
        awaitPass()

        assertTrue(!pass.isCancelled)
        fixture.state.resumeForegroundWorkAfterAppLock()
        awaitPass()
        assertEquals(listOf("last-warmed"), storeReads.toList())
    }

    /** Avatars cleared while the pass waits for its first read, as a sign-out does, are not put back. */
    @Test
    fun clearingTheAvatarsDuringTheWaitEndsThePass() {
        val row = directRow("cleared")
        val release = startPassHeldBeforeItsFirstRead(row)

        AvatarImageLoader.clear()
        release.countDown()
        awaitPass()

        assertEquals(emptyList<String>(), storeReads.toList())
        assertNull(row.readyStoredAvatarBitmap(account()))
    }

    /** A trigger after such a clear starts over instead of relying on the pass the clear has ended. */
    @Test
    fun aTriggerAfterAClearReplacesTheEndedPass() {
        val row = directRow("again")
        val release = startPassHeldBeforeItsFirstRead(row)
        val endedPass = checkNotNull(controller.photoThumbnailWarm.storedPictures.job)
        AvatarImageLoader.clear()

        controller.warmVisibleChatListMedia(listOf(row), avatarWarmLimit = 1)
        assertNotSame(endedPass, controller.photoThumbnailWarm.storedPictures.job)
        release.countDown()
        awaitPass()
        awaitMain { endedPass.isCompleted }

        assertNotNull(row.readyStoredAvatarBitmap(account()))
        assertEquals(listOf("again"), storeReads.toList())
    }

    /** Publishes [rows] as the attached chat list of the app on screen, without a list update. */
    private fun showChats(vararg rows: ChatListItem) {
        controller.items = rows.toList()
        fixture.state.attachChatsController(controller)
        fixture.state.suppression = NotificationSuppression(inForeground = true)
        fixture.state.appLock.onAppForegrounded()
    }

    /** Turns App Lock on, which shows it at once. */
    private fun lockApp() {
        Shadow
            .extract<ShadowBiometricManager>(
                RuntimeEnvironment.getApplication().getSystemService(BiometricManager::class.java),
            ).setCanAuthenticate(true)
        fixture.state.appLock.updateRequired(true)
        awaitMain { fixture.state.appLock.screenVisible }
    }

    /** Opens App Lock as a successful authentication does. */
    private fun unlockApp() = fixture.state.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)

    /** Binds the account's block list again, as a new chat list does, and lets its first load name [blocked]. */
    private fun loadBlockList(vararg blocked: BlockedUserFfi) {
        val blocks = fixture.state.runtimeMirrors.blocks
        blocks.stop()
        fixture.state.liveSubscriptionOverrides.blockList = {
            object : BlockListSubscriptionInterface {
                /** Names the blocked accounts the list starts with. */
                override fun snapshot() = BlockListSnapshotFfi(1uL, blocked.toList())

                /** Never reports a later change. */
                override suspend fun next(): BlockListSnapshotFfi = awaitCancellation()
            }
        }
        fixture.state.bindBlockListMirror(account())
        awaitMain { blocks.revision == 1uL }
    }

    /**
     * Starts a pass over [row] and returns once it waits in the policy check before its first read. Every pass waits
     * there until the returned latch opens. Without it, a check that finishes at once lets the pass start its read
     * before the test's next line.
     */
    private fun startPassHeldBeforeItsFirstRead(row: ChatListItem): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldContext =
            object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                /** Keeps the policy on this context. */
                override fun getApplicationContext(): Context = this

                /** Holds the policy's Battery Saver question. */
                override fun getSystemService(name: String): Any? {
                    if (name == Context.POWER_SERVICE) {
                        entered.countDown()
                        check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
                    }
                    return super.getSystemService(name)
                }
            }
        AvatarPreWarmPolicy.attach(heldContext)
        controller.warmVisibleChatListMedia(listOf(row), avatarWarmLimit = 1)
        awaitMain { entered.count == 0L }
        assertTrue(checkNotNull(controller.photoThumbnailWarm.storedPictures.job).isActive)
        return release
    }

    /** Lets the running pass, if any, finish. */
    private fun awaitPass() {
        val storedPictures = controller.photoThumbnailWarm.storedPictures
        awaitMain { storedPictures.job?.isCompleted != false }
    }

    /** Runs one chat list update over [rows] and lets the pass it started finish. */
    private fun update(
        vararg rows: ChatListItem,
        limit: Int = rows.size,
    ) {
        controller.warmVisibleChatListMedia(rows.toList(), limit)
        awaitPass()
    }

    /** Runs main-thread work until [condition] holds. */
    private fun awaitMain(condition: () -> Boolean) =
        runBlocking {
            withTimeout(WAIT_MS) {
                while (!condition()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(1L)
                }
            }
        }

    /** Turns the system's Battery Saver on or off for the policy the app attaches at startup. */
    private fun batterySaver(enabled: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        AvatarPreWarmPolicy.attach(context)
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(enabled)
    }

    /** Robolectric has no Android Keystore, so the disk copies of this test are sealed with a fixed key. */
    private fun installDisplayAvatarKey() {
        PersistentDisplayAvatars::class.java
            .getDeclaredField("cachedKey")
            .apply { isAccessible = true }
            .set(fixture.state.displayAvatars, SecretKeySpec(ByteArray(32) { 7 }, "AES"))
    }

    /** The fixture's active account. */
    private fun account(): String = checkNotNull(fixture.state.activeAccountRef)

    /** The contact's direct chat, whose picture MDK stores as [reference], or holds for policy when null. */
    private fun directRow(reference: String?) =
        ChatListItem(
            group = ZeroFetchGuardFixtures.group(pending = false, name = ""),
            latest = null,
            otherMemberAccount = SENDER_HEX,
            memberCount = 2,
            memberSnapshot = ZeroFetchGuardFixtures.membersSnapshot(SENDER_HEX),
            selectedPresentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal("Mallory"),
                    avatar = SelectedAvatarFfi.RemoteImage(SENDER_PICTURE_URL, "picture-key"),
                    titleSource = PresentationSourceFfi.PEER_PROFILE,
                    avatarSource = PresentationSourceFfi.PEER_PROFILE,
                    peerId = SENDER_HEX,
                    resolution = PresentationResolutionFfi.CACHED,
                ),
            selectedAvatarAsset =
                AvatarAssetFfi(
                    "profile:$SENDER_HEX",
                    reference,
                    if (reference == null) AvatarAvailabilityFfi.MISSING else AvatarAvailabilityFfi.READY,
                    if (reference == null) {
                        AvatarAcquisitionStateFfi.HELD_FOR_POLICY
                    } else {
                        AvatarAcquisitionStateFfi.IDLE
                    },
                    1uL,
                    64uL,
                ),
        )

    /** MDK's stored bytes for [reference]. */
    private fun storedBytes(reference: String): AvatarBytesFfi {
        val bytes = solidPng()
        return AvatarBytesFfi(
            reference = reference,
            availability = AvatarAvailabilityFfi.READY,
            contentRevision = 1uL,
            byteCount = bytes.size.toULong(),
            deferred = false,
            bytes = bytes,
            mediaType = "image/png",
            width = picturePx.toUInt(),
            height = picturePx.toUInt(),
        )
    }

    /** A lossless green picture. */
    private fun solidPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(picturePx, picturePx, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private companion object {
        const val WAIT_MS = 30_000L
    }
}
