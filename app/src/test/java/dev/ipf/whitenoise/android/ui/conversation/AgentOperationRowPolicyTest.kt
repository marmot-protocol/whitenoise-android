package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentOperationRowPolicyTest {
    @Test
    fun onlyALiveOperationUsesTheDedicatedRow() {
        // projectedDeleted, optimisticallyDeleted, invalidated -> dedicated row
        listOf(
            Triple(false, false, false) to true,
            Triple(true, false, false) to false,
            Triple(false, true, false) to false,
            Triple(false, false, true) to false,
        ).forEach { (flags, expected) ->
            assertEquals(
                "$flags",
                expected,
                shouldRenderDedicatedAgentOperationRow(
                    projectedDeleted = flags.first,
                    optimisticallyDeleted = flags.second,
                    invalidated = flags.third,
                ),
            )
        }
    }
}
