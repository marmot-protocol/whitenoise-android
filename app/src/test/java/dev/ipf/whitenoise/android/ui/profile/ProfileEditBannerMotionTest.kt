package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A delayed profile may introduce a banner after the reader has already seen the empty form. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditBannerMotionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun delayedBannerMovesTheAvatarAndNameTogether() = verifyBanner(motion = true)

    @Test fun reducedMotionShowsTheFinalBannerHeightImmediately() = verifyBanner(motion = false)

    private fun verifyBanner(motion: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = profilePortTestState(context, "alice", "01".repeat(32))
        val profile = CompletableDeferred<UserProfileMetadataFfi>()
        val url = "https://profile-motion.invalid/banner.png"
        AvatarImageLoader.putCachedBanner(url, context.resources.displayMetrics.widthPixels, ImageBitmap(32, 16))
        rule.setUiOtherContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                ProfileEditScreen(
                    appState = state,
                    onBack = {},
                    cachedProfile = { null },
                    loadProfile = { profile.await() },
                    publishProfile = { error("Unexpected publication") },
                    resolveAddress = { null },
                    resolveLightning = { false },
                )
            }
        }
        val avatar = rule.onNodeWithTag("profile.avatar", useUnmergedTree = true)
        val name = rule.onNodeWithTag("profile.name_field", useUnmergedTree = true)
        val before = name.fetchSemanticsNode().boundsInRoot.top
        val initialAvatar = avatar.fetchSemanticsNode().boundsInRoot
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { profile.complete(profilePortTestMetadata("Alice").copy(banner = url)) }
        val tops =
            List(8) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
                val top = name.fetchSemanticsNode().boundsInRoot.top
                val currentAvatar = avatar.fetchSemanticsNode().boundsInRoot
                assertEquals(initialAvatar.height, currentAvatar.height, 1f)
                assertEquals(before - initialAvatar.top, top - currentAvatar.top, 1f)
                top
            }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        val end = name.fetchSemanticsNode().boundsInRoot.top
        val banner = rule.onNodeWithTag("profile.banner", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(banner.height > 0f && end - before >= banner.height)
        assertTrue((listOf(before) + tops + end).zipWithNext().all { (first, next) -> next >= first })
        if (motion) {
            assertTrue("Expected intermediate header positions in $tops", tops.any { it > before && it < end })
        } else {
            assertTrue("Unexpected intermediate header positions in $tops", tops.all { it == before || it == end })
            assertEquals(end, tops.last(), 1f)
        }
    }
}
