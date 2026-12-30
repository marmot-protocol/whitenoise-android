package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who may place an opening chat once a send in it could not reach the newest messages. */
class SentMessageReturnTest {
    private val navigation =
        ConversationNavigationState(initialFollowedLatestId = null, surfaceState = ConversationSurfaceState())

    /** The opening chat takes its position back only until the reader moves the transcript. */
    @Test
    fun aReaderScrollAfterAFailedReturnKeepsThePosition() {
        failTheReturn()
        navigation.cancelForReaderScroll()
        assertFalse(navigation.sentReturn.failed)
    }

    /** A jump to a quoted message, mention or kept message counts as the reader's move too. */
    @Test
    fun aMessageJumpAfterAFailedReturnKeepsThePosition() {
        failTheReturn()
        navigation.beginTranscriptTarget()
        assertFalse(navigation.sentReturn.failed)
    }

    /** So does a jump to a search result. */
    @Test
    fun aSearchJumpAfterAFailedReturnKeepsThePosition() =
        runTest {
            failTheReturn()
            navigation.launchSearchTarget(this) {}
            assertFalse(navigation.sentReturn.failed)
        }

    /** Jump to newest, which cancels every navigation job, counts as the reader's move as well. */
    @Test
    fun aJumpToNewestAfterAFailedReturnKeepsThePosition() {
        failTheReturn()
        navigation.cancelJobs()
        assertFalse(navigation.sentReturn.failed)
    }

    /** A message jump that starts while the return still runs keeps the position when that return fails later. */
    @Test
    fun aMessageJumpDuringAReturnIgnoresItsLateFailure() {
        val report = navigation.sentReturn.begin()
        navigation.beginTranscriptTarget()
        assertFalse(navigation.sentReturn.pending)
        report(false)
        assertFalse(navigation.sentReturn.failed)
    }

    /** Ends a send that could not reach the newest messages, which gives the position back to the opening chat. */
    private fun failTheReturn() {
        navigation.sentReturn.begin()(false)
        assertTrue(navigation.sentReturn.failed)
    }
}
