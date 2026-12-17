package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A profile last-message jump must refuse a target deleted, hidden, invalidated or expired after
 * the row was shown, instead of centering its placeholder (#4892).
 */
class ConversationFocusTargetGateTest {
    @Test fun liveTargetStaysShowable() {
        assertFalse(gate(record = record("g", "m", at = 10uL)))
    }

    @Test fun deletedInvalidatedAndExpiredTargetsAreUnavailable() {
        val live = record("g", "m", at = 10uL)
        assertTrue(gate(record = live.copy(deleted = true)))
        assertTrue(gate(record = live.copy(invalidationStatus = "LosingBranch")))
        assertTrue(gate(record = record("g", "m", at = 10uL, expiresAt = 1uL)))
    }

    @Test fun locallyDeletedAndHiddenTargetsAreUnavailable() {
        val live = record("g", "m", at = 10uL)
        assertTrue(gate(record = live, deletedLocally = true))
        assertTrue(gate(record = live, hiddenIds = setOf("m")))
        assertFalse(gate(record = live, hiddenIds = setOf("other")))
    }

    @Test fun missingTargetIsUnavailable() {
        assertTrue(gate(record = null))
    }

    private fun gate(
        record: dev.ipf.marmotkit.TimelineMessageRecordFfi?,
        deletedLocally: Boolean = false,
        hiddenIds: Set<String> = emptySet(),
    ): Boolean =
        isNoLongerShowableForProfileJump(
            record = record,
            deletedLocally = deletedLocally,
            hiddenIds = hiddenIds,
            nowMillis = NOW_MILLIS,
        )

    private companion object {
        const val NOW_MILLIS = 1_000_000L
    }
}
