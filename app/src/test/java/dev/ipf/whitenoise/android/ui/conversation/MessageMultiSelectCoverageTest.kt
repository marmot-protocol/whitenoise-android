package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.ui.conversation.messages.MessageActionKind
import dev.ipf.whitenoise.android.ui.conversation.messages.messageActionKinds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageMultiSelectCoverageTest {
    @Test
    fun longPressMenuOffersSelectEntry() {
        fun actions(canSelect: Boolean) =
            messageActionKinds(
                canReply = false,
                canEdit = false,
                canSelect = canSelect,
                canSelectText = false,
                canCopyText = false,
                canSpeak = false,
                canForward = false,
                canSave = false,
                canInfo = false,
            )

        assertEquals(listOf(MessageActionKind.Select), actions(canSelect = true))
        assertTrue(actions(canSelect = false).isEmpty())
    }
}
