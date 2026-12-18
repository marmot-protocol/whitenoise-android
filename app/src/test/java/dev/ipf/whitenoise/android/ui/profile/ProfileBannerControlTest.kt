package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en")
class ProfileBannerControlTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun emptyBannerIsATappableWideImagePlaceholder() {
        var opened = false
        composeRule.setUiOtherContent {
            ProfileBannerControl(bannerUrl = null, isValid = true, isUploading = false, onClick = { opened = true })
        }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_placeholder)).assertIsDisplayed()
        composeRule
            .onNodeWithTag(PROFILE_BANNER_CONTROL_TAG)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertTrue(opened)
    }

    @Test fun profileLoadingNeverFlashesTheEmptyBannerState() {
        composeRule.setUiOtherContent {
            ProfileBannerControl(
                bannerUrl = null,
                isValid = true,
                isUploading = false,
                isProfileLoaded = false,
                onClick = {},
            )
        }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_placeholder)).assertDoesNotExist()
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsNotEnabled()
    }

    @Test fun invalidBannerShowsInlineErrorAndRemainsRepairable() {
        var opened = false
        composeRule.setUiOtherContent {
            ProfileBannerControl(bannerUrl = null, isValid = false, isUploading = false, onClick = { opened = true })
        }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_invalid)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).performClick()
        assertTrue(opened)
    }

    @Test fun uploadingBannerShowsProgressAndDisablesConflictingTap() {
        var opened = false
        composeRule.setUiOtherContent {
            ProfileBannerControl(bannerUrl = null, isValid = true, isUploading = true, onClick = { opened = true })
        }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_uploading)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsNotEnabled().performClick()
        assertTrue(!opened)
    }

    @Test fun replacingExistingBannerKeepsProgressVisibleOverThePreview() {
        var isUploading by mutableStateOf(false)
        composeRule.setUiOtherContent {
            ProfileBannerControl(
                bannerUrl = "https://example.com/banner.jpg",
                isValid = true,
                isUploading = isUploading,
                imageLoader = { _, _ -> ImageBitmap(3, 1) },
                onClick = {},
            )
        }
        composeRule.runOnIdle { isUploading = true }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_uploading)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsNotEnabled()
    }

    @Test fun existingBannerUsesTheWidePreviewInsteadOfTheEmptyPlaceholder() {
        composeRule.setUiOtherContent {
            ProfileBannerControl(
                bannerUrl = "https://example.com/banner.jpg",
                isValid = true,
                isUploading = false,
                imageLoader = { _, _ -> null },
                onClick = {},
            )
        }
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_placeholder)).assertDoesNotExist()
    }

    @Test fun changingOrClearingBannerUrlNeverRetainsThePreviousBitmap() {
        var bannerUrl by mutableStateOf<String?>("https://example.com/one.jpg")
        val loadedUrls = mutableListOf<String>()
        composeRule.setUiOtherContent {
            ProfileBannerControl(
                bannerUrl = bannerUrl,
                isValid = true,
                isUploading = false,
                imageLoader = { url, _ ->
                    loadedUrls += url
                    ImageBitmap(2, 1)
                },
                onClick = {},
            )
        }
        composeRule.waitForIdle()
        assertEquals(listOf("https://example.com/one.jpg"), loadedUrls)
        composeRule.runOnIdle { bannerUrl = "https://example.com/two.jpg" }
        composeRule.waitForIdle()
        assertEquals(
            listOf("https://example.com/one.jpg", "https://example.com/two.jpg"),
            loadedUrls,
        )
        composeRule.runOnIdle { bannerUrl = null }
        composeRule.onNodeWithText(app.getString(R.string.profile_banner_placeholder)).assertIsDisplayed()
    }

    /** A late owner must retry the same banner URL so MDK can check the correct profile. */
    @Test fun bannerRetriesWhenTheOwnerBecomesAvailable() {
        var owner by mutableStateOf<String?>(null)
        val requests = mutableListOf<String?>()
        composeRule.setUiOtherContent {
            val profile = owner
            ProfileBannerControl(
                bannerUrl = "https://example.com/late-owner.jpg",
                isValid = true,
                isUploading = false,
                owner = profile,
                imageLoader = { _, _ ->
                    requests += profile
                    null
                },
                onClick = {},
            )
        }
        composeRule.runOnIdle { owner = "peer" }
        composeRule.waitForIdle()
        assertEquals(listOf(null, "peer"), requests)
    }

    /** A 3x device asks the loader for the physical width it draws, not for the avatar cap (#2762). */
    @Test
    @Config(qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun bannerAsksTheLoaderForItsRenderedPhysicalWidth() {
        val requestedWidths = mutableListOf<Int>()
        composeRule.setUiOtherContent {
            ProfileBannerControl(
                bannerUrl = "https://example.com/banner.jpg",
                isValid = true,
                isUploading = false,
                imageLoader = { _, targetWidthPx ->
                    requestedWidths += targetWidthPx
                    ImageBitmap(targetWidthPx, targetWidthPx / 2)
                },
                onClick = {},
            )
        }
        composeRule.waitForIdle()
        assertEquals(listOf(app.resources.displayMetrics.widthPixels), requestedWidths)
        assertTrue("a 3x banner must ask for far more than the 512px avatar cap", requestedWidths.first() > 512)
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsDisplayed()
    }

    @Test fun avatarOverlapsTheWideBannerAndNpubRemainsCopyable() {
        var avatarOpened = false
        var npubCopied = false
        composeRule.setUiOtherContent {
            Box(Modifier.width(360.dp)) {
                ProfileHeroHeader(
                    title = "Clever Pony",
                    seed = "seed",
                    npub = "npub1ajm54...pswgq06f",
                    pictureUrl = null,
                    bannerUrl = null,
                    bannerValid = true,
                    bannerUploading = false,
                    avatarImageAvailable = false,
                    pictureInvalid = false,
                    onEditBanner = {},
                    onOpenPicture = { avatarOpened = true },
                    onEditPicture = {},
                    onCopyNpub = { npubCopied = true },
                )
            }
        }
        val bannerBounds =
            composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).fetchSemanticsNode().boundsInRoot
        val avatarBounds =
            composeRule.onNodeWithTag(PROFILE_HEADER_AVATAR_TAG).fetchSemanticsNode().boundsInRoot
        val nameBounds =
            composeRule.onNodeWithTag(PROFILE_HEADER_NAME_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(2f, bannerBounds.width / bannerBounds.height, 0.05f)
        assertTrue(avatarBounds.top < bannerBounds.bottom)
        assertTrue(avatarBounds.bottom > bannerBounds.bottom)
        assertTrue(nameBounds.top > bannerBounds.bottom)
        composeRule.onNodeWithTag(PROFILE_HEADER_AVATAR_TAG).performClick()
        composeRule.onNodeWithText("npub1ajm54...pswgq06f").performClick()
        assertTrue(avatarOpened)
        assertTrue(npubCopied)
    }

    @Test fun unresolvedAssetsKeepTheWholeHeroHiddenAndNonInteractive() {
        var bannerOpened = false
        var avatarOpened = false
        composeRule.setUiOtherContent {
            Box(Modifier.width(360.dp)) {
                ProfileHeroHeader(
                    title = "Clever Pony",
                    seed = "seed",
                    npub = "npub1ajm54...pswgq06f",
                    pictureUrl = "https://example.com/avatar.jpg",
                    bannerUrl = "https://example.com/banner.jpg",
                    bannerValid = true,
                    bannerUploading = false,
                    contentReady = false,
                    avatarImageAvailable = false,
                    pictureInvalid = false,
                    onEditBanner = { bannerOpened = true },
                    onOpenPicture = { avatarOpened = true },
                    onEditPicture = {},
                    onCopyNpub = {},
                )
            }
        }
        composeRule.onNodeWithTag(PROFILE_HERO_LOADING_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_BANNER_CONTROL_TAG).assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag(PROFILE_HEADER_AVATAR_TAG).assertIsNotEnabled().performClick()
        assertTrue(!bannerOpened)
        assertTrue(!avatarOpened)
    }
}
