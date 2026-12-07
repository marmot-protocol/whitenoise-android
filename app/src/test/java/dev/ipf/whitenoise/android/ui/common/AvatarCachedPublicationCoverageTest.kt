package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.profile.ProfileAvatar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for #3557: a mounted placeholder whose own load failed adopts pixels another consumer later
 * publishes for the same key, with no fetch of its own, no recovery event and no identity change, and every
 * URL-backed recoverable avatar call site takes part in that adoption.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AvatarCachedPublicationCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val online = AtomicBoolean(false)
    private val fetches = AtomicInteger()

    /** Starts every case with an empty cache and a fetcher that fails until the test brings it online. */
    @Before
    fun attachFetcher() {
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            fetches.incrementAndGet()
            check(online.get()) { "synthetic transient failure" }
            Base64.getDecoder().decode(PNG)
        }
    }

    /** Retires detached loader work and the fetcher after each composition. */
    @After
    fun resetLoader() {
        AvatarImageLoader.resetProfileImageFetcherForTests()
        AvatarImageLoader.clear()
    }

    /**
     * Consumer A (the profile header) fails and stays visible; after the cooldown a newly mounted consumer B
     * (a list avatar) loads the same URL. Both end up showing it, and only B's request fetched successfully.
     */
    @Test
    fun visibleFailedConsumerAdoptsAnotherConsumersSuccess() {
        val secondMounted = mutableStateOf(false)
        composeRule.setContent {
            Column {
                Box(Modifier.size(64.dp)) { ProfileAvatar(name = "Alice", owner = "alice", url = URL) }
                if (secondMounted.value) Avatar(title = "Bob", seed = "bob", size = 48.dp, pictureUrl = URL)
            }
        }
        composeRule.waitUntil(5_000) { fetches.get() == 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("A").assertExists()
        // Joins A's request, so its failure is recorded before the cooldown is expired below.
        assertNull(runBlocking { AvatarImageLoader.load(URL) })

        composeRule.runOnIdle {
            AvatarImageLoader.expireFailureCooldownForTests()
            online.set(true)
            secondMounted.value = true
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { AvatarImageLoader.peek(URL) != null }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("A").assertDoesNotExist()
        composeRule.onNodeWithText("B").assertDoesNotExist()
        assertEquals(2, fetches.get())
        assertEquals(0, AvatarImageLoader.waitingPublicationKeyCount())
    }

    /** Another URL's success neither wakes the placeholder into a fetch nor changes what it shows. */
    @Test
    fun unrelatedPublicationLeavesThePlaceholderAlone() {
        composeRule.setContent {
            Avatar(title = "Alice", seed = "alice", size = 48.dp, pictureUrl = URL)
        }
        composeRule.waitUntil(5_000) { fetches.get() == 1 }
        composeRule.waitForIdle()

        online.set(true)
        runBlocking { checkNotNull(AvatarImageLoader.load("$URL/other")) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("A").assertExists()
        assertEquals(2, fetches.get())
        assertEquals(1, AvatarImageLoader.waitingPublicationKeyCount())
    }

    /** Removing the placeholder releases its cache registration, so no observer outlives it. */
    @Test
    fun disposedPlaceholderReleasesItsWait() {
        val mounted = mutableStateOf(true)
        composeRule.setContent {
            if (mounted.value) Avatar(title = "Alice", seed = "alice", size = 48.dp, pictureUrl = URL)
        }
        composeRule.waitUntil(5_000) { fetches.get() == 1 }
        composeRule.waitForIdle()
        assertEquals(1, AvatarImageLoader.waitingPublicationKeyCount())
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { AvatarImageLoader.waitingPublicationKeyCount() == 0 }
    }

    private companion object {
        const val URL = "https://profiles.example/adopt-me"
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    }
}
