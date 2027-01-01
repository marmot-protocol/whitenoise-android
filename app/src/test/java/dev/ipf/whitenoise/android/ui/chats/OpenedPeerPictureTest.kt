package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureReference
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachChatListKnowing
import dev.ipf.whitenoise.android.ui.profile.PersonProfileOwner
import dev.ipf.whitenoise.android.ui.profile.rememberOpenedProfileAvatar
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises the profile-to-row handoff with a stale selection and a delayed native policy result. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class OpenedPeerPictureTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val fetchedUrls = CopyOnWriteArrayList<String>()
    private var chats: ChatsController? = null

    /** Release the synthetic photo and restore the process-wide profile loader. */
    @After
    fun tearDown() {
        chats?.onCleared()
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** Provide an unblocked viewer and a recording loader without contacting a real photo host. */
    private fun viewerWithSyntheticProfile(): WhiteNoiseAppState {
        val state = ShotsFixtures.singleAccountAppState(ACCOUNT_REF, "aa".repeat(32))
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            TINY_PNG
        }
        state.profiles.npubs.put(PEER, "npub-alice")
        return state
    }

    /** The first block snapshot can arrive after the profile has shown an already cached photo. */
    @Test
    fun warmProfileWaitsForAnUnblockedSnapshot() {
        val state = ShotsFixtures.singleAccountAppState(ACCOUNT_REF, "aa".repeat(32))
        AvatarImageLoader.clear()
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        assertNotNull(AvatarImageLoader.decodeAndCache(PHOTO_URL, TINY_PNG, lifetime))
        val owner = PersonProfileOwner { true }
        composeRule.setContent { rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL) }
        composeRule.runOnIdle {
            assertNull(state.profiles.openedPeerAvatars[PEER])
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        }
        composeRule.waitUntil(5_000) { state.profiles.openedPeerAvatars[PEER]?.url == PHOTO_URL }
    }

    /** The visible profile can recover after the first fetch failed without reopening the profile. */
    @Test
    fun profileObservesLatePixelsWithoutAnotherRequest() {
        val state = viewerWithSyntheticProfile()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            byteArrayOf()
        }
        val owner = PersonProfileOwner { true }
        composeRule.setContent { rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL) }
        composeRule.waitUntil(5_000) { fetchedUrls.isNotEmpty() }
        composeRule.runOnIdle { assertNull(state.profiles.openedPeerAvatars[PEER]) }
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        assertNotNull(AvatarImageLoader.decodeAndCache(PHOTO_URL, TINY_PNG, lifetime))
        composeRule.waitUntil(5_000) { state.profiles.openedPeerAvatars[PEER]?.url == PHOTO_URL }
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** A URL-only presentation can reuse a preview. An MDK selection immediately takes precedence. */
    @Test
    fun legacyDmAvatarReusesOnlyTheOpenedProfileUntilTheCacheIsCleared() {
        val state = viewerWithSyntheticProfile()
        chats = state.attachChatListKnowing(legacyDm().group)
        val stale = "https://profiles.example/older.png"
        assertNotNull(AvatarImageLoader.decodeAndCache(stale, TINY_PNG, AvatarImageLoader.currentCacheLifetime()))
        val row = mutableStateOf<ChatListItem?>(heldRow(stale))
        val opened = mutableStateOf(false)
        val owner = PersonProfileOwner { true }
        composeRule.setContent {
            Box(Modifier.testTag("avatar")) {
                row.value?.let { item ->
                    ChatRowAvatar(state, item, "Alice", ACCOUNT_REF, PEER, true, true, false) {
                        opened.value = true
                    }
                }
            }
            if (opened.value) rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL)
        }
        val avatar = composeRule.onNodeWithTag("avatar")

        fun showsPhoto(): Boolean {
            val pixels = avatar.captureToImage().toPixelMap()
            return pixels[pixels.width / 2, pixels.height / 2].toArgb() == Color.BLUE
        }
        assertTrue(!showsPhoto())
        assertTrue(fetchedUrls.isEmpty())
        avatar.performTouchInput { click() }
        composeRule.waitUntil(5_000) { state.profiles.openedPeerAvatars[PEER] != null }
        composeRule.runOnIdle {
            opened.value = false
            row.value = heldRow(stale)
        }
        assertTrue("The stale row must not reveal unrelated cached pixels", !showsPhoto())
        composeRule.runOnIdle { row.value = legacyDm() }
        assertTrue("The profile's picture should replace the monogram", showsPhoto())
        composeRule.runOnIdle {
            row.value = null
            AvatarImageLoader.clearStoredAvatarsWithPrefix(ContactPictureReference.cacheKeyPrefix("owner", "other"))
        }
        composeRule.runOnIdle { row.value = legacyDm() }
        assertTrue("Changing another contact's private photo must preserve the opened photo", showsPhoto())
        composeRule.runOnIdle { row.value = heldRow("https://profiles.example/replacement.png") }
        assertTrue("A changed photo must not inherit the reveal", !showsPhoto())
        composeRule.runOnIdle { row.value = legacyDm(acquisition = AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT) }
        assertTrue(!showsPhoto())
        composeRule.runOnIdle { row.value = legacyDm().copy(inviteConfirmationUnresolved = true) }
        assertTrue(!showsPhoto())
        composeRule.runOnIdle { row.value = legacyDm() }
        assertTrue(showsPhoto())
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER, false, 1L))),
                accountRef = ACCOUNT_REF,
            )
        }
        assertTrue(!showsPhoto())
        composeRule.runOnIdle {
            row.value = heldRow(PHOTO_URL)
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), accountRef = ACCOUNT_REF)
            AvatarImageLoader.clear()
        }
        assertNotNull(AvatarImageLoader.decodeAndCache(PHOTO_URL, TINY_PNG, AvatarImageLoader.currentCacheLifetime()))
        assertTrue(!showsPhoto())
        assertEquals(listOf(PHOTO_URL), fetchedUrls.toList())
    }

    /** A runtime reset preserves public bytes but revokes permission to reuse them on a legacy row. */
    @Test
    fun runtimeChangeRetiresTheOpenedPhoto() = assertHandoffRetired { AvatarImageLoader.clearStoredAvatars() }

    /** Manage Storage clears this viewer’s stored avatars using an account prefix. */
    @Test
    fun accountCacheClearRetiresTheOpenedPhoto() =
        assertHandoffRetired {
            AvatarImageLoader.clearStoredAvatarsWithPrefix("$STORED_AVATAR_KEY_PREFIX$ACCOUNT_REF:")
        }

    /** Check that the public image is still warm so a cache miss cannot mask a stale handoff. */
    private fun assertHandoffRetired(clear: () -> Unit) {
        val state = viewerWithSyntheticProfile()
        val owner = PersonProfileOwner { true }
        composeRule.setContent { rememberOpenedProfileAvatar(state, owner, PEER, PHOTO_URL) }
        composeRule.waitUntil(5_000) { state.profiles.openedPeerAvatars[PEER] != null }
        composeRule.runOnIdle {
            assertNotNull(state.openedPeerPicture(legacyDm(), ACCOUNT_REF, PHOTO_URL))
            clear()
        }
        composeRule.runOnIdle {
            assertNotNull(AvatarImageLoader.peek(PHOTO_URL))
            assertNull(state.openedPeerPicture(legacyDm(), ACCOUNT_REF, PHOTO_URL))
        }
    }

    private fun heldRow(url: String) = legacyDm(url, AvatarAcquisitionStateFfi.HELD_FOR_POLICY)

    /** An accepted peer with a URL-only presentation unless an acquisition is specified. */
    private fun legacyDm(
        url: String = PHOTO_URL,
        acquisition: AvatarAcquisitionStateFfi? = null,
    ): ChatListItem =
        ChatListItem(
            group = ShotsFixtures.group("44".repeat(32), "", emptyList(), "22".repeat(32)),
            latest = null,
            otherMemberAccount = PEER,
            memberCount = 2,
            memberSnapshot = null,
            selectedAvatarAsset =
                acquisition?.let {
                    AvatarAssetFfi(
                        target = "profile:$PEER",
                        reference = null,
                        availability = AvatarAvailabilityFfi.MISSING,
                        acquisition = acquisition,
                        contentRevision = 1uL,
                        byteCount = 0uL,
                    )
                },
            selectedPresentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal("Alice"),
                    avatar = SelectedAvatarFfi.RemoteImage(url, "peer"),
                    titleSource = PresentationSourceFfi.PEER_PROFILE,
                    avatarSource = PresentationSourceFfi.PEER_PROFILE,
                    peerId = PEER,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
        )

    private companion object {
        const val ACCOUNT_REF = "viewer"
        val PEER = "bb".repeat(32)
        const val PHOTO_URL = "https://profiles.example/profile.png"
        val TINY_PNG: ByteArray =
            ByteArrayOutputStream()
                .also { out ->
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.BLUE)
                        compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }.toByteArray()
    }
}
