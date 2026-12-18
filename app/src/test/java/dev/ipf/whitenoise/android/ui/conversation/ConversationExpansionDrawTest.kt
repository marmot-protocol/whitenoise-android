package dev.ipf.whitenoise.android.ui.conversation

import android.view.View
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** dispatchOnPreDraw returns true when at least one listener cancels the draw. */
@RunWith(RobolectricTestRunner::class)
class ConversationExpansionDrawTest {
    /** The newly grown row cannot display its newest edge before the reading offset is applied. */
    @Test
    fun measuredEndIsHiddenUntilTheOwnerPlacesTheContinuation() =
        runTest {
            val view = View(ApplicationProvider.getApplicationContext())
            val observer = view.viewTreeObserver
            assertFalse(observer.dispatchOnPreDraw())
            view.holdPreviewDuringExpansion(this) {
                assertTrue(view.isLayoutRequested)
                assertTrue(observer.dispatchOnPreDraw())
            }
            assertFalse(observer.dispatchOnPreDraw())
        }

    /** A drag replacing the command must release the current preview immediately. */
    @Test
    fun cancellationReleasesTheDrawEvenIfTheRowNeverGrows() =
        runTest {
            val view = View(ApplicationProvider.getApplicationContext())
            val command = view.holdPreviewDuringExpansion(this) { CompletableDeferred<Unit>().await() }
            assertTrue(view.viewTreeObserver.dispatchOnPreDraw())
            command.cancelAndJoin()
            assertFalse(view.viewTreeObserver.dispatchOnPreDraw())
        }

    /** Even a stalled scroll clock cannot prevent the rest of the window from drawing. */
    @Test
    fun aStalledCommandCannotKeepCancellingDraws() =
        runTest {
            val view = View(ApplicationProvider.getApplicationContext())
            view.holdPreviewDuringExpansion(this) {
                repeat(3) { assertTrue(view.viewTreeObserver.dispatchOnPreDraw()) }
                assertFalse(view.viewTreeObserver.dispatchOnPreDraw())
            }
        }
}
