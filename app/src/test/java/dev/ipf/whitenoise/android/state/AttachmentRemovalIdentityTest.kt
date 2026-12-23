package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi.REMOVED
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Journal mapping keeps exact owners, source slots and aliases without copying native attachment policy. */
class AttachmentRemovalIdentityTest {
    /** Every removal state evicts the original slot, including completed but unretained local uploads. */
    @Test fun allStatesMatchOriginalSlotAndBothMessageAliases() {
        AttachmentBodyRemovalStateFfi.entries.forEach { state ->
            val identity = AttachmentRemovalIdentity.from("Account|label", removal(state))
            assertTrue(identity.matchesKey("Account|label|AB|CD|4"))
            assertTrue(identity.matchesKey("Account|label|ab|ef|4"))
            assertFalse(identity.matchesKey("Account|label|ab|cd|1"))
            assertFalse(identity.matchesKey("account|label|ab|cd|4"))
            assertFalse(identity.matchesKey("Account|label|ba|cd|4"))
        }
    }

    /** Persisted source provenance finds a different display alias across every epoch and size. */
    @Test fun persistedSourceFindsDifferentDisplayAliasWithoutTouchingOtherSlot() {
        val identity = AttachmentRemovalIdentity.from("a", removal())
        assertTrue(identity.matchesSource(DisplayThumbnailSource("a|ab|aa|4", 99uL, "tag", "EF")))
        assertFalse(identity.matchesSource(DisplayThumbnailSource("a|ab|aa|0", 99uL, "tag", "ef")))
        assertFalse(identity.matchesSource(DisplayThumbnailSource("b|ab|aa|4", 99uL, "tag", "ef")))
    }

    /** A native unsigned index that Android cannot represent must leave the page unacknowledged. */
    @Test(expected = IllegalArgumentException::class)
    fun unrepresentableSlotIsRejected() {
        AttachmentRemovalIdentity.from("a", removal().copy(attachmentIndex = UInt.MAX_VALUE))
    }

    /** One source slot shared by fixtures, independent of the compacted accepted-attachment list. */
    private fun removal(state: AttachmentBodyRemovalStateFfi = REMOVED) =
        AttachmentBodyRemovalFfi(
            groupIdHex = "ab",
            messageIdHex = "cd",
            sourceMessageIdHex = "ef",
            attachmentIndex = 4u,
            state = state,
        )
}
