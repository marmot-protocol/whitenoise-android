package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.composer.LocalComposerResumeImeBottom
import dev.ipf.whitenoise.android.ui.conversation.composer.composerBottomClusterModifier
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerBottomInset
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A ready transcript can draw while its keyboard is still hidden. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationComposerResumeImeTest : ConversationScrollCoordinatorTestSupport() {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** Only the original focused window keeps the paused height until the restore settles or intent changes. */
    @Test
    fun earlyDrawingKeepsThePausedInsetWhileStaleOwnersAndCancellationReleaseIt() =
        runTest {
            val owner = ConversationScrollCoordinator(RecordingScrollWriter())
            val size = IntSize(360, 780)
            val snapshot =
                ConversationForegroundSnapshot(
                    owner.bookmark(anchor("paused", listIndex = 0)),
                    ConversationForegroundGeometry(420, 280, 320),
                    focusedComposerWindow = size,
                )
            val first = owner.beginForegroundRestore(snapshot)
            owner.releaseForegroundRestoreGate(first)
            assertEquals(280, owner.foregroundSnapshot?.composerImeBottom(size))
            assertEquals(0, snapshot.composerImeBottom(IntSize(780, 360)))
            assertEquals(0, snapshot.copy(focusedComposerWindow = null).composerImeBottom(size))
            val replacement = owner.beginForegroundRestore(snapshot)
            owner.cancelForegroundRestore(first)
            assertEquals(280, owner.foregroundSnapshot?.composerImeBottom(size))
            owner.completeRestore(replacement, snapshot.geometry, anchorIndex = null, tailIndex = 0)
            assertNull(owner.foregroundSnapshot)
            owner.beginForegroundRestore(snapshot)
            owner.cancelForegroundRestoreForUserIntent()
            assertNull(owner.foregroundSnapshot)
        }

    /** The cluster pays the tallest applicable inset once, even mid-restore or with a custom input. */
    @Test
    fun theReturningImeAndNavigationStripNeverAddToThePausedHeight() {
        lateinit var view: View
        val paused = mutableIntStateOf(280)
        val emoji = mutableStateOf(false)
        var budget = 0.dp
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalComposerResumeImeBottom provides paused.intValue) {
                Box(Modifier.fillMaxSize().testTag("window"), contentAlignment = Alignment.BottomCenter) {
                    Box(composerBottomClusterModifier(emoji.value)) {
                        budget = rememberComposerBottomInset(emoji.value, usesScaffoldHold = true).value
                        Box(Modifier.height(40.dp).testTag("editor"))
                    }
                }
            }
        }
        rule.waitForIdle()
        assertInset(view, live = 0, expected = 280)
        assertEquals(280.dp, budget)
        assertInset(view, live = 140, expected = 280)
        assertInset(view, live = 280, expected = 280)
        assertInset(view, live = 320, expected = 320)
        emoji.value = true
        assertInset(view, live = 280, expected = 24)
        emoji.value = false
        paused.intValue = 0
        assertInset(view, live = 140, expected = 140)
        assertInset(view, live = 0, expected = 24)
    }

    /** Dispatches an unanimated Android keyboard inset and checks actual editor layout. */
    private fun assertInset(
        view: View,
        live: Int,
        expected: Int,
    ) {
        rule.runOnIdle {
            val insets =
                WindowInsets
                    .Builder()
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, live))
                    .setVisible(WindowInsets.Type.ime(), live > 0)
                    .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 24))
                    .setVisible(WindowInsets.Type.navigationBars(), true)
                    .build()
            view.dispatchApplyWindowInsets(insets)
        }
        rule.waitForIdle()
        val window = rule.onNodeWithTag("window").getUnclippedBoundsInRoot()
        val editor = rule.onNodeWithTag("editor").getUnclippedBoundsInRoot()
        assertEquals(expected.dp, window.bottom - editor.bottom)
    }
}
