package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOperationRowPolicyTest {
    /** An operation that is deleted or invalidated falls back to the ordinary row instead of the dedicated one. */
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

    @Test
    fun deleteDialogUsesOneGuardForBothMutationPaths() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/AgentOperationRow.kt")
                .functionBody("AgentOperationDeleteDialog")

        assertTrue(
            "dialog must expose one busy state",
            "var deleteInFlight by remember" in source,
        )
        assertTrue(
            "both delete callbacks must reject re-entry",
            source.split("if (!deleteInFlight)").size - 1 == 2,
        )
        assertTrue(
            "the dialog must disable every delete action while busy",
            "deleteInFlight = deleteInFlight" in source,
        )
        assertTrue(
            "both mutations must release the guard",
            source.split("deleteInFlight = false").size - 1 == 2,
        )
    }
}
