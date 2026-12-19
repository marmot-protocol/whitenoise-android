package dev.ipf.whitenoise.android.ui.navigation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** The mounted host refresh reacts to presentation changes even while its visible chat rows remain frozen. */
@RunWith(RobolectricTestRunner::class)
class ConversationShortcutRefreshEffectTest {
    @get:Rule val composeRule = createComposeRule()

    /** Nicknames and native off-window projections republish; decoded pixels from both caches refresh pins only. */
    @Test fun presentationChangesRefreshMountedPins() {
        val profile = mutableIntStateOf(0)
        val targets = mutableIntStateOf(0)
        val title = mutableStateOf("Original")
        val publications = mutableListOf<String>()
        val pinRefreshes = mutableListOf<Pair<Int?, Int?>>()
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        composeRule.setContent {
            ConversationShortcutRefreshEffect(
                owner = this,
                accountRef = "personal",
                ready = true,
                deferred = false,
                targetRevision = { targets.intValue.toLong() },
                profileRevision = { profile.intValue },
                publish = { publications += title.value },
                refreshPins = {
                    pinRefreshes +=
                        AvatarImageLoader.peekBitmap(PROFILE)?.getPixel(0, 0) to
                        GroupAvatarImageLoader.peek(GROUP)?.asAndroidBitmap()?.getPixel(0, 0)
                },
            )
        }
        awaitPublication { publications.lastOrNull() == "Original" }
        composeRule.runOnIdle {
            title.value = "Private nickname"
            profile.intValue += 1
        }
        awaitPublication { publications.lastOrNull() == "Private nickname" }
        composeRule.runOnIdle {
            title.value = "Native rename"
            targets.intValue += 1
        }
        awaitPublication { publications.lastOrNull() == "Native rename" }
        assertEquals(3, publications.size)
        assertTrue(pinRefreshes.isEmpty())
        composeRule.runOnIdle { AvatarImageLoader.putCached(PROFILE, pixels(Color.BLUE)) }
        awaitPublication { pinRefreshes.lastOrNull()?.first == Color.BLUE }
        composeRule.runOnIdle { GroupAvatarImageLoader.putCached(GROUP, pixels(Color.RED)) }
        awaitPublication { pinRefreshes.lastOrNull()?.second == Color.RED }
        composeRule.runOnIdle { GroupAvatarImageLoader.clear() }
        awaitPublication { pinRefreshes.lastOrNull()?.second == null }
        // Decoded pixels never re-issued the Direct Share inventory.
        assertEquals(3, publications.size)
    }

    /** A projection revision republishes from inside the effect without recomposing its caller. */
    @Test fun revisionChangesRepublishWithoutRecomposingTheCaller() {
        val targets = mutableIntStateOf(0)
        var callerCompositions = 0
        var publications = 0
        composeRule.setContent {
            callerCompositions += 1
            ConversationShortcutRefreshEffect(
                owner = this,
                accountRef = "personal",
                ready = true,
                deferred = false,
                targetRevision = { targets.intValue.toLong() },
                profileRevision = { 0 },
                publish = { publications += 1 },
                refreshPins = {},
            )
        }
        awaitPublication { publications == 1 }
        val settled = callerCompositions
        composeRule.runOnIdle { targets.intValue += 1 }
        awaitPublication { publications == 2 }
        assertEquals(settled, callerCompositions)
    }

    /** A profile or nickname revision also republishes from inside the effect without recomposing the shell. */
    @Test fun profileChangesRepublishWithoutRecomposingTheCaller() {
        val profile = mutableIntStateOf(0)
        var callerCompositions = 0
        var publications = 0
        composeRule.setContent {
            callerCompositions += 1
            ConversationShortcutRefreshEffect(
                owner = this,
                accountRef = "personal",
                ready = true,
                deferred = false,
                targetRevision = { 0L },
                profileRevision = { profile.intValue },
                publish = { publications += 1 },
                refreshPins = {},
            )
        }
        awaitPublication { publications == 1 }
        val settled = callerCompositions
        composeRule.runOnIdle { profile.intValue += 1 }
        awaitPublication { publications == 2 }
        assertEquals(settled, callerCompositions)
    }

    /** An unavailable account cancels queued publication and pin refresh, and disposal ends all observation. */
    @Test fun unavailableAndDisposedOwnersCannotPublish() {
        val ready = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        var publications = 0
        var pinRefreshes = 0
        composeRule.setContent {
            if (mounted.value) {
                ConversationShortcutRefreshEffect(
                    owner = this,
                    accountRef = "personal",
                    ready = ready.value,
                    deferred = false,
                    targetRevision = { 0L },
                    profileRevision = { 0 },
                    publish = { publications += 1 },
                ) { pinRefreshes += 1 }
            }
        }
        awaitPublication { publications == 1 }
        composeRule.runOnIdle { ready.value = false }
        composeRule.waitForIdle()
        AvatarImageLoader.putCached(PROFILE, pixels(Color.GREEN))
        settle()
        assertEquals(1, publications)
        assertEquals(0, pinRefreshes)
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        GroupAvatarImageLoader.putCached(GROUP, pixels(Color.BLUE))
        settle()
        assertEquals(1, publications)
        assertEquals(0, pinRefreshes)
    }

    /**
     * A list covered by a conversation keeps advancing its revision for mounted sheets, but Direct Share is only
     * seen outside the app: a burst re-projects nothing, a stop publishes what was missed, and return republishes.
     */
    @Test fun coveredListDefersRepublicationUntilItsReturnOrAStop() {
        val targets = mutableIntStateOf(0)
        val deferred = mutableStateOf(false)
        val host = TestLifecycleOwner()
        var publications = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides host) {
                ConversationShortcutRefreshEffect(
                    owner = this,
                    accountRef = "personal",
                    ready = true,
                    deferred = deferred.value,
                    targetRevision = { targets.intValue.toLong() },
                    profileRevision = { 0 },
                    publish = { publications += 1 },
                    refreshPins = {},
                )
            }
        }
        awaitPublication { publications == 1 }
        composeRule.runOnIdle { deferred.value = true }
        settle()
        assertEquals("covering the list is not itself a change", 1, publications)
        repeat(3) {
            composeRule.runOnIdle { targets.intValue += 1 }
            settle()
        }
        assertEquals("hidden bursts do not re-project the targets", 1, publications)
        composeRule.runOnIdle { host.registry.currentState = Lifecycle.State.CREATED }
        assertEquals("leaving the app publishes the missed bursts", 2, publications)
        composeRule.runOnIdle { host.registry.currentState = Lifecycle.State.RESUMED }
        composeRule.runOnIdle { deferred.value = false }
        awaitPublication { publications == 3 }
        settle()
        assertEquals(3, publications)
    }

    /** Pump Android's paused main queue so the production coalescing delay reaches its publication boundary. */
    private fun awaitPublication(predicate: () -> Boolean) {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            predicate()
        }
    }

    /** Advance beyond the production debounce after recomposition to prove an absent publication stays absent. */
    private fun settle() {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600)) }
        composeRule.waitForIdle()
    }

    /** Synthetic decoded pixels exercise the cache's real publication path without any network loader. */
    private fun pixels(color: Int) =
        Bitmap
            .createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            .apply {
                eraseColor(color)
            }.asImageBitmap()

    /** A host whose stop the test drives directly; the effect observes it through [LocalLifecycleOwner]. */
    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle = registry
    }

    private companion object {
        const val PROFILE = "https://example.invalid/avatar.png"
        const val GROUP = "personal|group|hash"
    }
}
