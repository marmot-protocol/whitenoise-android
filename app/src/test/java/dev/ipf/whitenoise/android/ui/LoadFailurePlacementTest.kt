package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.ConversationSearchPageDirection
import dev.ipf.whitenoise.android.state.conversationLoadFailureEdge
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.common.loadFailurePlacement
import org.junit.Assert.assertEquals
import org.junit.Test

class LoadFailurePlacementTest {
    @Test
    fun placementFollowsFailureAndRetainedContent() {
        listOf(
            Triple(false, false, LoadFailurePlacement.None),
            Triple(false, true, LoadFailurePlacement.None),
            Triple(true, false, LoadFailurePlacement.FullScreen),
            Triple(true, true, LoadFailurePlacement.Inline),
        ).forEach { (failure, content, expected) ->
            assertEquals("failure=$failure content=$content", expected, loadFailurePlacement(failure, content))
        }
    }

    /** Places page failures at the edge owned by the failed pagination direction. */
    @Test
    fun pagingFailureStaysAtTheAffectedTimelineEdge() {
        assertEquals(
            ConversationLoadFailureEdge.TOP,
            conversationLoadFailureEdge(true, ConversationSearchPageDirection.OLDER),
        )
        assertEquals(
            ConversationLoadFailureEdge.BOTTOM,
            conversationLoadFailureEdge(true, ConversationSearchPageDirection.NEWER),
        )
        assertEquals(
            ConversationLoadFailureEdge.TOP,
            conversationLoadFailureEdge(false, ConversationSearchPageDirection.NEWER),
        )
    }
}
