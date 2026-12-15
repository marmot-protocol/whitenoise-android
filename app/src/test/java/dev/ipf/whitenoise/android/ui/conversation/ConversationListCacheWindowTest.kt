package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationListCacheWindowTest {
    /** A cancelled command must leave the replacement's window intact and restore drag prefetch when idle. */
    @Test
    fun overlappingTailJumpsRestoreOnlyTheirOwnBudget() =
        runTest {
            val cache = ConversationListCacheWindow()
            val density = Density(2.625f)

            fun ahead() = with(cache) { density.calculateAheadWindow(1140) }

            assertFalse(cache.isNonScrollCachingEnabled)
            assertEquals(252, ahead())
            val first = launch(start = CoroutineStart.UNDISPATCHED) { cache.retainTail { awaitCancellation() } }
            assertEquals(1260, ahead())
            cache.retainTail {
                first.cancelAndJoin()
                assertEquals(1260, ahead())
                assertEquals(1260, with(cache) { density.calculateBehindWindow(1140) })
            }
            assertEquals(252, ahead())
        }
}
