package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.mainKotlinFiles
import org.junit.Assert.assertEquals
import org.junit.Test

/** Invariant gate: a new account whose relays are still being set up is not asked to repair them (#6094). */
class MissingInboxRelaysCoverageTest {
    /**
     * Only the owner that waits for account setup may judge an inbox list. A screen, or one of its retry paths, that
     * judged a list it had read itself would call [supportRelayState] and fail here.
     */
    @Test fun onlyTheOwnerThatWaitsForAccountSetupJudgesTheInboxList() {
        assertEquals(mapOf("RelaySetupWait.kt" to 1), callsOf("supportRelayState"))
    }

    /** Each screen that asks for a missing list has one path to that answer, which its retry runs again. */
    @Test fun everyScreenThatAsksForRelaysUsesTheOwnerOnce() {
        assertEquals(mapOf("ChatsNewMessageFab.kt" to 1, "SupportScreen.kt" to 1), callsOf("watchReceivingRelays"))
    }

    /** Counts the calls of [function] in each production file that has any. */
    private fun callsOf(function: String): Map<String, Int> {
        val call = Regex("""(?<!fun )\b$function\(""")
        return mainKotlinFiles()
            .flatMap { file -> call.findAll(file.readText()).map { file.name } }
            .groupingBy { it }
            .eachCount()
    }
}
