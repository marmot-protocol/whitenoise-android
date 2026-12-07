package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invitation feedback reports MDK's acceptance of the invite commit, never the recipient's delivery. The add-member
 * results are owned by `AtomicAdminInviteTest` and the add-to-groups result by `ProfileGroupInviteWaitTest` and
 * `ProfileAddableGroupsTest`; this gate keeps any production path from reporting a fixed "sent" result.
 */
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
