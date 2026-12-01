package dev.ipf.whitenoise.android.ui

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.ui.chats.ChatListItemAvatar
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Profile/member/reply avatar rendering cannot revive a captured private bitmap after account invalidation. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class PrivateContactAvatarSurfaceTest {
    @get:Rule val composeRule = createComposeRule()

    /** Missing or unreadable private bytes retain current native public pixels but never the old account's. */
    @Test fun missingPrivatePictureUsesCurrentPublicPixels() = assertPublicFallback(corrupt = false)

    /** A corrupt local selection may use current public pixels without borrowing a retired owner's image. */
    @Test fun corruptPrivatePictureUsesCurrentPublicPixels() = assertPublicFallback(corrupt = true)

    /** Renders the real sender slot after deleting or corrupting its private bytes, then revokes its owner. */
    private fun assertPublicFallback(corrupt: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val root = context.noBackupFilesDir.resolve("fallback-pictures")
        val store = ContactPictureStore(context.getSharedPreferences("fallback-pictures", 0), root)
        var account = "a"
        PrivateContactAvatarLoader.attach(store) { account }
        store.save("a", "contact", "", "", ContactPictureChange.Replace(contactPicturePng(Color.RED))) { true }
        val reference = checkNotNull(store.reference("a", "contact"))
        val file = root.resolve(reference.owner).resolve(reference.fileName)
        if (corrupt) file.writeText("unreadable image") else check(file.delete())
        AvatarImageLoader.clearStoredAvatars()
        val source = PrivateContactAvatarLoader.source(reference, null)
        val bytes = contactPicturePng(Color.BLUE)
        val public = BitmapFactory.decodeByteArray(bytes, 0, bytes.size).asImageBitmap()
        composeRule.setContent {
            WhiteNoiseTheme {
                Row(Modifier.testTag("sender-slot")) {
                    MessageSenderAvatarSlot(true, "Maya", "contact", source, true, false, {}, public)
                }
            }
        }

        /** Samples the centre of the actual rendered avatar surface rather than its source bitmap. */
        fun pixel(): Int {
            val bitmap = composeRule.onNodeWithTag("sender-slot").captureToImage().asAndroidBitmap()
            return bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        }
        assertEquals(Color.BLUE, pixel())
        composeRule.runOnIdle {
            account = "b"
            AvatarImageLoader.clearStoredAvatars()
        }
        composeRule.waitForIdle()
        assertNotEquals(Color.BLUE, pixel())
        assertNotEquals(Color.RED, pixel())
    }

    /** Both avatar surfaces prefer current private pixels and drop every captured image after owner invalidation. */
    @Test fun privateImagePrecedesCapturedPixelsAndOldOwnerDisappearsOnNextFrame() {
        val context = RuntimeEnvironment.getApplication()
        val store =
            ContactPictureStore(
                context.getSharedPreferences("surface-pictures", 0),
                context.noBackupFilesDir.resolve("surface-pictures"),
            )
        var account = "a"
        PrivateContactAvatarLoader.attach(store) { account }
        store.save("a", "contact", "", "", ContactPictureChange.Replace(contactPicturePng(Color.RED))) { true }
        val source = PrivateContactAvatarLoader.source(checkNotNull(store.reference("a", "contact")), null)
        val privateImage = runBlocking { AvatarImageLoader.load(source) }
        val publicBytes = contactPicturePng(Color.BLUE)
        val public = BitmapFactory.decodeByteArray(publicBytes, 0, publicBytes.size).asImageBitmap()
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    Box(Modifier.testTag("identity")) { Avatar("Maya", "contact", 64.dp, source, public) }
                    Row(Modifier.testTag("sender-slot")) {
                        MessageSenderAvatarSlot(true, "Maya", "contact", source, true, false, {}, public)
                    }
                }
            }
        }

        /** Samples the centre of the actual rendered avatar surface rather than its source bitmap. */
        fun pixel(tag: String = "identity"): Int {
            val image = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            return image.getPixel(image.width / 2, image.height / 2)
        }
        assertEquals(Color.RED, pixel())
        assertEquals("The real sender wrapper must preserve private precedence", Color.RED, pixel("sender-slot"))
        assertEquals(Color.RED, checkNotNull(privateImage).asAndroidBitmap().getPixel(0, 0))
        composeRule.runOnIdle {
            account = "b"
            AvatarImageLoader.clearStoredAvatars()
        }
        composeRule.waitForIdle()
        assertNotEquals(Color.RED, pixel())
        assertNotEquals(Color.BLUE, pixel())
        assertNotEquals(Color.RED, pixel("sender-slot"))
        assertNotEquals(Color.BLUE, pixel("sender-slot"))
    }

    /**
     * #3535: after a cold start the peer's public picture is decoded but the private picture chosen for them is not.
     * The direct row's first frame shows the monogram, never the public pixels, then the private picture.
     */
    @Test fun coldDirectRowNeverShowsThePublicPictureItsPrivateOverrideReplaces() {
        val pixel = renderColdDirectRow(privateFileMissing = false)

        assertNotEquals("the first frame must not show the replaced public picture", Color.BLUE, pixel())
        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil(SETTLE_TIMEOUT_MS) { pixel() == Color.RED }
    }

    /** A public picture already decoded elsewhere in the session does not stand in for the pending override. */
    @Test fun coldDirectRowWithItsPublicPictureCachedWaitsForThePrivateOne() {
        val pixel = renderColdDirectRow(privateFileMissing = false, publicCachedByUrl = true)

        assertNotEquals("the first frame must not show the replaced public picture", Color.BLUE, pixel())
        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil(SETTLE_TIMEOUT_MS) { pixel() == Color.RED }
    }

    /** A private selection whose file is gone still falls back to the peer's public picture. */
    @Test fun coldDirectRowWithAMissingPrivateFileShowsThePublicPicture() {
        val pixel = renderColdDirectRow(privateFileMissing = true)

        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil(SETTLE_TIMEOUT_MS) { pixel() == Color.BLUE }
    }

    /**
     * Renders the real chat-row avatar of an unnamed direct chat with frames held. Only the peer's public picture
     * (blue) is decoded, as the first-frame preparation leaves it; the private picture (red) is on disk only.
     * Returns a sampler of the rendered avatar's centre pixel.
     */
    private fun renderColdDirectRow(
        privateFileMissing: Boolean,
        publicCachedByUrl: Boolean = false,
    ): () -> Int {
        val context = RuntimeEnvironment.getApplication()
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoDrafts),
                accountIdHexResolver = { SELF },
                accounts = listOf(AccountSummaryFfi(OWNER, SELF, true, false, false, true, false)),
                activeAccountRef = OWNER,
            )
        val store = state.contactPictureStore
        store.save(OWNER, PEER, "", "", ContactPictureChange.Replace(contactPicturePng(Color.RED))) { true }
        val reference = checkNotNull(store.reference(OWNER, PEER))
        if (privateFileMissing) {
            val root = context.noBackupFilesDir.resolve("contact-pictures")
            check(root.resolve(reference.owner).resolve(reference.fileName).delete())
        }
        if (publicCachedByUrl) {
            // Seeding the profile warms the private picture off the main thread. Seed before the clear below, which
            // evicts a warm that already landed and retires one still decoding, so the picture stays only on disk.
            state.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER, null, "Maya", PUBLIC_URL))
        }
        AvatarImageLoader.clearStoredAvatars()
        val asset =
            AvatarAssetFfi(
                GROUP,
                "stored-$GROUP",
                AvatarAvailabilityFfi.READY,
                AvatarAcquisitionStateFfi.IDLE,
                1uL,
                1_024uL,
            )
        val publicBytes = contactPicturePng(Color.BLUE)
        val public = BitmapFactory.decodeByteArray(publicBytes, 0, publicBytes.size).asImageBitmap()
        check(AvatarImageLoader.restoreStoredAvatar(checkNotNull(asset.cacheKey(OWNER)), public, null))
        if (publicCachedByUrl) {
            // The private handle carries the public URL as its fallback, and that URL is already decoded.
            AvatarImageLoader.putCached(PUBLIC_URL, public)
            val source = checkNotNull(state.contactAvatarSource(PEER, OWNER))
            check(PrivateContactAvatarLoader.isPrivate(source))
            // Every reader of the handle, the row's nested Avatar included, withholds the cached public picture.
            assertNull(AvatarImageLoader.peek(source))
        }
        val item = directChatItem(asset)
        assertNull("the private picture is still only on disk", AvatarImageLoader.cachedImage(reference.cacheKey))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.testTag("row-avatar")) { ChatListItemAvatar(item, state, OWNER, "Maya", 64.dp) }
            }
        }
        return {
            val bitmap = composeRule.onNodeWithTag("row-avatar").captureToImage().asAndroidBitmap()
            bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        }
    }

    /** An unnamed direct chat with [PEER], whose public picture is [asset]. */
    private fun directChatItem(asset: AvatarAssetFfi): ChatListItem {
        val row =
            notificationChatListRow().copy(
                groupIdHex = GROUP,
                title = "",
                groupName = "",
                conversationKind = ChatConversationKindFfi.DIRECT,
                lastMessage = null,
            )
        val presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal("Maya"),
                avatar = SelectedAvatarFfi.RemoteImage("https://example.invalid/peer.png", "peer-picture"),
                titleSource = PresentationSourceFfi.PEER_PROFILE,
                avatarSource = PresentationSourceFfi.PEER_PROFILE,
                peerId = PEER,
                resolution = PresentationResolutionFfi.CACHED,
            )
        val item = chatListItemFromProjection(row, presentation, asset, activeAccountIdHex = SELF)
        check(item.avatarAccount == PEER)
        return item
    }

    /** Drafts are irrelevant to avatars. */
    private object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val OWNER = "a"
        const val SETTLE_TIMEOUT_MS = 5_000L
        const val PUBLIC_URL = "https://example.invalid/peer-cached.png"
        val SELF = "11".repeat(32)
        val PEER = "aa".repeat(32)
        val GROUP = "d1".repeat(16)
    }
}
