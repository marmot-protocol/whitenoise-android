package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invitation feedback reports MDK's acceptance of the invite commit, never the recipient's delivery: every add-member
 * and add-to-groups result carries the acceptance MDK returned, and no production path uses a fixed "sent" result.
 */
class InviteFeedbackCoverageTest {
    @Test
    fun everyAddMemberResultCarriesAnAcceptance() {
        val source = conversationControllerSource()
        val calls = Regex("""(?<!ConversationController\.)\bpresentInviteAccepted\(""").findAll(source).toList()

        assertTrue("expected the direct and reconciled add-member results", calls.size >= 2)
        calls.forEach { call ->
            val arguments =
                source
                    .kotlinBlockFrom(call.range.last, "presentInviteAccepted call", opening = '(', closing = ')')
                    .removeSurrounding("(", ")")
                    .trim()
                    .trimEnd(',')
            assertTrue(
                "presentInviteAccepted must end with MDK's acceptance: $arguments",
                Regex("""(?:\bacceptance|InviteAcceptance\.UNCONFIRMED)$""").containsMatchIn(arguments),
            )
        }
    }

    @Test
    fun addMemberResultTitleFollowsTheAcceptance() {
        val body = conversationControllerSource().functionBody("presentInviteAccepted")

        assertTrue(body.contains("acceptance.singleInviteTitle()"))
        assertTrue(body.contains("acceptance.withSkippedDetail("))
        assertEquals(emptyList<String>(), fixedInviteResults(body))
    }

    @Test
    fun addToGroupsResultCollectsEveryGroupsAcceptance() {
        val profileGroups = appModuleSource("$STATE/AppStateProfileGroups.kt")
        val attempt = profileGroups.functionBody("inviteProfileToGroup")
        val fanOut = profileGroups.functionBody("inviteProfileToGroups")
        val toast = appModuleSource("$STATE/AppStatePresentation.kt").functionBody("profileGroupInviteToast")

        assertTrue(profileGroups.contains("): Result<InviteAcceptance>? ="))
        assertTrue(attempt.contains("result.inviteAcceptance()"))
        assertTrue(fanOut.contains("attempt.onSuccess(acceptances::add)"))
        assertTrue(fanOut.contains("acceptances = acceptances"))
        assertTrue(toast.contains("outcome.acceptances"))
    }

    @Test
    fun noProductionPathReportsAnInvitationAsSent() {
        val offenders =
            appModuleFile("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> fixedInviteResults(file.readText()).map { "${file.name}: $it" } }
                .toList()

        assertEquals(emptyList<String>(), offenders)
    }

    private fun fixedInviteResults(source: String) = SENT_INVITE_TITLE.findAll(source).map { it.value }.toList()

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        val SENT_INVITE_TITLE = Regex("""R\.string\.toast_invites?_sent\w*""")
    }
}
