package dev.ipf.whitenoise.android.ui.chats

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The wait before a test says that no picture was requested. These lists take their time on purpose, and the request
 * comes only once they are done, so a wait that gives up earlier would miss it and let such a test pass.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class AwaitPictureWorkTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val requests = CopyOnWriteArrayList<String>()

    /** Forgets the pictures and gives the loader its own downloads back. */
    @After
    fun tearDown() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    /** One step that takes three times as long as the pause that tests used to make here. */
    @Test
    fun aListThatTakesLongIsWaitedFor() = assertRequestIsSeen(steps = 1, millis = 450L)

    /** Several steps, each on its own shorter than that pause. */
    @Test
    fun everyStepOfAListIsWaitedFor() = assertRequestIsSeen(steps = 6, millis = 60L)

    /** Steps that end at once, so none of them is still running when the test looks. */
    @Test
    fun stepsTooShortToBeSeenAreWaitedFor() = assertRequestIsSeen(steps = 200, millis = 0L)

    /** Draws a list that needs [steps] of [millis] each and checks that the wait sees the request it ends with. */
    private fun assertRequestIsSeen(
        steps: Int,
        millis: Long,
    ) {
        AvatarImageLoader.clear()
        AvatarImageLoader.attachScopedFetcher { _, _, url, _, _ ->
            requests += url
            ChatPictureStage.pictureBytes
        }
        composeRule.setContent { SlowList(steps, millis) }
        composeRule.awaitPictureWork()
        assertEquals(listOf(PICTURE), requests.toList())
    }

    /** Computes for [steps] of [millis] in the background and only then asks for the picture of its only row. */
    @Composable
    @Suppress("FunctionNaming")
    private fun SlowList(
        steps: Int,
        millis: Long,
    ) {
        var row by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            repeat(steps) { withContext(Dispatchers.Default) { Thread.sleep(millis) } }
            row = PICTURE
        }
        row?.let { LaunchedEffect(it) { AvatarImageLoader.load(it, publicUrl = true) } }
    }

    private companion object {
        const val PICTURE = "https://profiles.example/slow.png"
    }
}
