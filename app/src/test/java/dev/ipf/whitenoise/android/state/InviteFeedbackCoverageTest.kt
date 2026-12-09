package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Test

/** #2238: a resolved event card on the first page draws on the conversation's first frame on any route. */
class InviteFeedbackCoverageTest {
    /** No production source names a fixed "invite sent" string. */
    @Test
    fun noProductionPathReportsAnInvitationAsSent() {
        val offenders =
            appModuleFile("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> SENT_INVITE_TITLE.findAll(file.readText()).map { "${file.name}: ${it.value}" } }
                .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    private companion object {
        val SENT_INVITE_TITLE = Regex("""R\.string\.toast_invites?_sent\w*""")
    }
}
