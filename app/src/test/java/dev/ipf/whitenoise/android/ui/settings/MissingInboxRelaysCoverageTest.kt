package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.mainKotlinFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant gate: a new account whose relays are still being set up is never asked to repair them (#6094). */
class MissingInboxRelaysCoverageTest {
    /** Every screen that judges the inbox list reads it through the owner that waits for account setup. */
    @Test fun everyScreenThatJudgesTheInboxListWaitsForAccountSetup() {
        val judges = mainKotlinFiles().filter { JUDGEMENT.containsMatchIn(it.readText()) }
        assertEquals(listOf("ChatsNewMessageFab.kt", "SupportScreen.kt"), judges.map { it.name })
        judges.forEach { file ->
            val calls = OWNER_CALL.findAll(file.readText()).count()
            assertTrue("${file.name} reads the inbox list without waiting for account setup", calls == 1)
        }
    }

    private companion object {
        val JUDGEMENT = Regex("""(?<!fun )\bsupportRelayState\(""")
        val OWNER_CALL = Regex("""(?<!fun )\bloadSettledRelayLists\(""")
    }
}
