package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation
import dev.ipf.whitenoise.android.ui.group.GroupDetailsHeader
import dev.ipf.whitenoise.android.ui.profile.AvatarFullScreenViewer
import dev.ipf.whitenoise.android.ui.profile.AvatarViewerImageState
import dev.ipf.whitenoise.android.ui.profile.decodeAvatarViewerBitmap
import dev.ipf.whitenoise.android.ui.profile.rememberAvatarViewerImageState
import dev.ipf.whitenoise.android.ui.profile.rememberImageAvailable
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Full-picture actions must keep their original-byte behavior when avatar pixels are already warm. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class AvatarViewerLocalAssetTest {
    @get:Rule val composeRule = createComposeRule()

    /** The group editor must check a peer's uncached picture under the peer, never as a group URL. */
    @Test fun coldPeerFallbackKeepsOwnerWhenCheckingEditorAvailability() {
        val available = AtomicBoolean()
        val bytes = largePng()
        AvatarImageLoader.attachScopedFetcher { viewer, owner, url, _, publicUrl ->
            bytes.takeIf { viewer == "viewer" && owner == "peer" && url == URL && !publicUrl }
        }
        val avatar =
            GroupAvatarPresentation(
                image = null,
                pictureUrl = URL,
                pictureDomain = MediaTrustDomain.publicProfiles("viewer"),
                profileOwner = "peer",
            )
        composeRule.setUiOtherContent(darkTheme = false) {
            val canOpen = avatar.rememberImageAvailable()
            SideEffect { available.set(canOpen) }
        }
        composeRule.waitUntil(5_000) { available.get() }
    }

    /** The viewer must use the captured account even when the ambient account has changed or gone away. */
    @Test fun fullGroupFallbackUsesBoundViewerAndPeerInsteadOfTheGroupSeed() {
        val loaded = AtomicBoolean()
        val bytes = largePng()
        AvatarImageLoader.attachScopedFetcher { viewer, owner, url, _, publicUrl ->
            bytes.takeIf { viewer == "viewer" && owner == "peer" && url == URL && !publicUrl }?.also {
                loaded.set(true)
            }
        }
        composeRule.setUiOtherContent(darkTheme = false) {
            AvatarFullScreenViewer(
                title = "Group",
                seed = "group",
                pictureUrl = URL,
                onDismiss = {},
                profileOwner = "peer",
                domain = MediaTrustDomain.publicProfiles("viewer"),
            )
        }
        composeRule.waitUntil(5_000) { loaded.get() }
    }

    /** A cold group URL must load both the header thumbnail and the original without a profile owner. */
    @Test fun coldLegacyUrlOpensGroupPictureWithoutProfileAttribution() {
        val bytes = largePng()
        val reads = AtomicInteger()
        val unexpected = AtomicBoolean()
        AvatarImageLoader.attachScopedFetcher { _, _, url, _, publicUrl ->
            if (!publicUrl || url != URL) {
                unexpected.set(true)
                null
            } else {
                reads.incrementAndGet()
                bytes
            }
        }
        composeRule.setUiOtherContent(darkTheme = false) {
            GroupDetailsHeader(
                title = "Group",
                subtitle = "3 members",
                description = "",
                seed = "group",
                pictureUrl = URL,
                archived = false,
                legacyPublicUrl = true,
            )
        }
        val avatar = composeRule.onNodeWithTag("chat_info.avatar")
        composeRule.waitUntil(5_000) { !avatar.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }
        val firstReads = reads.get()
        avatar.assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) { reads.get() > firstReads }
        assertEquals(1, firstReads)
        assertTrue(!unexpected.get())
    }

    @Before
    @After
    fun clearLoader() {
        AvatarImageLoader.resetProfileImageFetcherForTests()
        AvatarImageLoader.clear()
    }

    /** Private display pixels are view-only, and changing their owner revokes even a captured warm image. */
    @Test fun privatePictureCannotExportAndAccountChangeDismissesViewer() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            // With a save owner present, only the picture being private can keep Save disabled.
            val appState = emptyAppState()
            val store =
                dev.ipf.whitenoise.android.state.ContactPictureStore(
                    context.getSharedPreferences("viewer-private", 0),
                    java.io.File(context.noBackupFilesDir, "viewer-private"),
                )
            var account = "a"
            dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
                .attach(store) { account }
            store.save(
                "a",
                "contact",
                "",
                "",
                dev.ipf.whitenoise.android.state.ContactPictureChange.Replace(
                    dev.ipf.whitenoise.android.state
                        .contactPicturePng(android.graphics.Color.RED),
                ),
            ) { true }
            val source =
                dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
                    .source(checkNotNull(store.reference("a", "contact")), null)
            val warm = AvatarImageLoader.load(source)
            val dismissed = AtomicBoolean(false)
            composeRule.setUiOtherContent {
                AvatarFullScreenViewer(
                    title = "Contact",
                    seed = "contact",
                    pictureUrl = source,
                    picture = warm,
                    onDismiss = { dismissed.set(true) },
                    appState = appState,
                )
            }
            composeRule.onNodeWithContentDescription(context.getString(R.string.actions)).performClick()
            composeRule.onNodeWithText(context.getString(R.string.media_save)).assertIsNotEnabled()
            composeRule.runOnIdle {
                account = "b"
                AvatarImageLoader.clearStoredAvatars()
            }
            org.junit.Assert.assertNull(AvatarImageLoader.peek(source))
            org.junit.Assert.assertFalse(
                dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
                    .belongsToActiveAccount(source),
            )
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) { dismissed.get() }
        }

    @Test fun warmPublicPictureKeepsSaveEnabled() {
        val bytes = largePng()
        val appState = emptyAppState()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> bytes }
        val preview = AvatarImageLoader.decodeAndCache(URL, bytes, AvatarImageLoader.currentCacheLifetime())
        assertNotNull(preview)
        composeRule.setUiOtherContent(darkTheme = false) {
            AvatarFullScreenViewer("Picture", "picture", URL, preview, onDismiss = {}, appState = appState)
        }
        composeRule.waitForIdle()
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithContentDescription(context.getString(R.string.actions)).performClick()
        val save = composeRule.onNodeWithText(context.getString(R.string.media_save))
        composeRule.waitUntil(5_000) { !save.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }
        save.assertIsEnabled()
    }

    @Test fun warmPublicPictureLoadsOriginalResolution() {
        val bytes = largePng()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> bytes }
        val preview =
            checkNotNull(AvatarImageLoader.decodeAndCache(URL, bytes, AvatarImageLoader.currentCacheLifetime()))
        assertEquals(512, preview.width)
        var observed: AvatarViewerImageState? = null
        composeRule.setContent {
            val state = rememberAvatarViewerImageState(URL, preview)
            SideEffect { observed = state }
        }
        composeRule.waitUntil(5_000) { observed is AvatarViewerImageState.Ready }
        assertEquals(1024, (observed as AvatarViewerImageState.Ready).bitmap.width)
    }

    @Test fun retainedOriginalUpgradesWarmPixelsWithoutNetworkOrRepeatedReads() {
        val bytes = largePng()
        val preview =
            checkNotNull(AvatarImageLoader.decodeAndCache("stored", bytes, AvatarImageLoader.currentCacheLifetime()))
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val requests = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            requests.incrementAndGet()
            error("unexpected network")
        }
        val reader: suspend () -> ByteArray? = {
            reads.incrementAndGet()
            release.await()
            bytes
        }
        val tick = mutableStateOf(0)
        var observed: AvatarViewerImageState? = null
        composeRule.setContent {
            Text(tick.value.toString())
            val state = rememberAvatarViewerImageState(null, preview, reader)
            SideEffect { observed = state }
        }
        try {
            composeRule.waitUntil(5_000) { reads.get() == 1 }
            assertSame(preview, (observed as AvatarViewerImageState.Local).image)
            release.complete(Unit)
            composeRule.waitUntil(5_000) { observed is AvatarViewerImageState.Ready }
            assertEquals(1024, (observed as AvatarViewerImageState.Ready).bitmap.width)
            composeRule.runOnIdle { tick.value++ }
            composeRule.waitForIdle()
            assertEquals(1, reads.get())
            assertEquals(0, requests.get())
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun replacedOwnerCannotRetainThePreviousFullResolutionPixels() {
        val bytes = largePng()
        val preview =
            checkNotNull(AvatarImageLoader.decodeAndCache("stored", bytes, AvatarImageLoader.currentCacheLifetime()))
        val picture = mutableStateOf<ImageBitmap?>(preview)
        val reader = mutableStateOf<suspend () -> ByteArray?>({ bytes })
        val replacementReads = AtomicInteger()
        var observed: AvatarViewerImageState? = null
        composeRule.setContent {
            val state = rememberAvatarViewerImageState(null, picture.value, reader.value)
            Text(state.javaClass.simpleName)
            SideEffect { observed = state }
        }
        composeRule.waitUntil(5_000) { observed is AvatarViewerImageState.Ready }
        composeRule.runOnIdle {
            picture.value = null
            reader.value = {
                replacementReads.incrementAndGet()
                null
            }
        }
        composeRule.waitForIdle()
        try {
            composeRule.waitUntil(5_000) { observed == AvatarViewerImageState.Failed }
        } catch (error: Throwable) {
            throw AssertionError(
                "Owner replacement left ${observed?.javaClass?.simpleName}; reads=${replacementReads.get()}",
                error,
            )
        }
    }

    /** The produced state's owner cleans Ready even when no parent bitmap effect is installed. */
    @Test fun removingTheStateOwnerRecyclesReadyWithoutAParentPixelEffect() {
        val bytes = largePng()
        val reader: suspend () -> ByteArray? = { bytes }
        val visible = mutableStateOf(true)
        var ready: Bitmap? = null
        composeRule.setContent {
            if (visible.value) {
                val state = rememberAvatarViewerImageState(null, null, reader)
                SideEffect {
                    if (state is AvatarViewerImageState.Ready) {
                        ready = state.bitmap
                        visible.value = false
                    }
                }
            }
        }
        composeRule.waitUntil(5_000) { ready?.isRecycled == true }
        assertTrue(checkNotNull(ready).isRecycled)
    }

    /** A blocking decoder cannot transfer orphan pixels into Ready after its owner is cancelled. */
    @Test fun cancelledOriginalDecodeRecyclesItsLateBitmapBeforeReady() =
        runTest {
            val bitmap = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var published: AvatarViewerImageState? = null
            val pending =
                launch {
                    val decoded =
                        decodeAvatarViewerBitmap(byteArrayOf(1)) {
                            entered.countDown()
                            // Model a native decoder that ignores interruption and returns only after its own work.
                            while (release.count > 0) runCatching { release.await() }
                            bitmap
                        }
                    if (decoded != null) published = AvatarViewerImageState.Ready(byteArrayOf(1), decoded)
                }
            runCurrent()
            val started = entered.await(5, TimeUnit.SECONDS)
            if (!started) release.countDown()
            assertTrue("decoder never started", started)
            pending.cancel()
            release.countDown()
            pending.cancelAndJoin()
            assertTrue(bitmap.isRecycled)
            assertNull(published)
        }

    @Test fun retainedSaveRechecksTheReaderAfterItsInitialRead() {
        val bytes = largePng()
        val preview =
            checkNotNull(AvatarImageLoader.decodeAndCache("stored", bytes, AvatarImageLoader.currentCacheLifetime()))
        val ownerValid = AtomicBoolean(true)
        val reads = AtomicInteger()
        val appState = emptyAppState()
        val reader: suspend () -> ByteArray? = {
            reads.incrementAndGet()
            bytes.takeIf { ownerValid.get() }
        }
        composeRule.setUiOtherContent(darkTheme = false) {
            AvatarFullScreenViewer(
                title = "Picture",
                seed = "picture",
                picture = preview,
                onDismiss = {},
                readLocalBytes = reader,
                appState = appState,
            )
        }
        composeRule.waitUntil(5_000) { reads.get() == 1 }
        composeRule.waitForIdle()
        ownerValid.set(false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = shadowOf(context.contentResolver)
        val insertsBeforeSave = resolver.insertStatements.size
        composeRule.onNodeWithContentDescription(context.getString(R.string.actions)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.media_save)).performClick()
        composeRule.waitUntil(5_000) { reads.get() == 2 }
        val failureText = context.getString(R.string.media_save_failed)
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText(failureText).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(insertsBeforeSave, resolver.insertStatements.size)
    }
}

private const val URL = "https://example.invalid/original.png"

private fun largePng(): ByteArray {
    val bitmap = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.BLUE)
    return ByteArrayOutputStream().use { out ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        out.toByteArray()
    }
}
