package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appMainKotlinFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #3289: every Android call to an MDK group change that can be refused as catching up or
 * undelivered goes through [runGroupChange], so the user is asked instead of seeing a bare failure. What
 * runGroupChange does with an answer is owned by `GroupChangeCommitLockTest` and `GroupDepartureQuestionTest`, and
 * the chat-list handover's binding by `ChatListAdminHandoverQuestionTest`.
 */
class GroupChangeAdmissionCoverageTest {
    /** Each guarded binding call sits inside a runGroupChange block opened a few lines above it. */
    @Test
    fun everyGuardedGroupChangeAsksTheUser() {
        val calls =
            sourceLines().flatMap { (name, lines) ->
                val admittedBodies = groupChangeBodies(lines)
                lines.indices
                    // Binding calls are unqualified inside marmotIo; a dotted call is a host wrapper, not MDK.
                    .filter { index -> GUARDED_CALL_REGEX.containsMatchIn(lines[index]) }
                    .filterNot { lines[it].contains("fun ") }
                    .map { index ->
                        Triple(name, index + 1, admittedBodies.filter { index - it.first in 1..WINDOW })
                    }
            }
        assertTrue("no guarded group change found; the gate is reading the wrong sources", calls.size >= MIN_CALLS)
        val unguarded = calls.filter { (_, _, bodies) -> bodies.isEmpty() }
        assertTrue(
            "group changes MDK can refuse must go through runGroupChange: " +
                unguarded.joinToString { "${it.first}:${it.second}" },
            unguarded.isEmpty(),
        )
    }

    /** runGroupChange holds the commit lock, so no change it runs may take that lock again. */
    @Test
    fun noGroupChangeTakesTheCommitLockInside() {
        val nested =
            sourceLines().flatMap { (name, lines) ->
                val bodiesByStart = groupChangeBodies(lines).associate { (body, start) -> start to body }
                lines.indices
                    .filter { "runGroupChange(" in lines[it] && "fun " !in lines[it] }
                    .filter { index ->
                        val body = bodiesByStart.getValue(index)
                        val change = lines.subList(body + 1, minOf(lines.size, body + NESTED_WINDOW))
                        change.any { "withGroupCommitLock(" in it }
                    }.map { "$name:${it + 1}" }
            }
        assertTrue("runGroupChange must not take the commit lock inside its change: $nested", nested.isEmpty())
    }

    /** Every user-visible retry keeps its action; membership actions also keep the exact affected people. */
    @Test
    fun retryQuestionsKeepActionAndAffectedPeople() {
        sourceLines().forEach { (name, lines) ->
            groupChangeBodies(lines).forEach { (body, start) ->
                val header = lines.subList(start, body + 1).joinToString(" ")
                assertTrue("$name:${start + 1} loses the action", "actionLabel =" in header)
                val native = lines.subList(body + 1, minOf(lines.size, body + WINDOW + 1)).joinToString(" ")
                if (MEMBER_CHANGE_REGEX.containsMatchIn(native)) {
                    assertTrue("$name:${start + 1} loses affected people", "affectedMemberIds =" in header)
                }
            }
        }
    }

    /** Start the existing distance bound at the callback body, excluding a multiline metadata argument list. */
    private fun groupChangeBodies(lines: List<String>): List<Pair<Int, Int>> =
        lines.indices.filter { "runGroupChange(" in lines[it] && "fun " !in lines[it] }.map { start ->
            var argumentDepth = 0
            val body =
                (start until minOf(lines.size, start + HEADER_WINDOW)).firstOrNull { index ->
                    val line =
                        lines[index]
                            .replace(STRING_LITERAL_REGEX, "")
                            .substringBefore("//")
                    argumentDepth += line.count { it == '(' } - line.count { it == ')' }
                    argumentDepth == 0 && line.trimEnd().endsWith(") {")
                } ?: error("Unbounded runGroupChange header at ${start + 1}")
            body to start
        }

    /** Metadata may contain an if block; admission starts after the entire argument list closes. */
    @Test
    fun metadataConditionDoesNotStartTheGuardedCallback() {
        val lines =
            listOf(
                "appState.runGroupChange(",
                "    account, group,",
                "    actionLabel = if (draft == null) {",
                "        R.string.remove_photo",
                "    } else { R.string.change_photo },",
                ") {",
                "    updateGroupImage(account, group, bytes, mediaType)",
                "}",
            )
        assertEquals(listOf(5 to 0), groupChangeBodies(lines))
    }

    /** Production Kotlin source lines cached once per test process under the app package. */
    private fun sourceLines(): List<Pair<String, List<String>>> = cachedSourceLines

    private companion object {
        val cachedSourceLines: List<Pair<String, List<String>>> by lazy {
            appMainKotlinFiles().map { file -> file.name to file.readLines() }
        }

        /** Binding methods whose MDK operation runs the group-change admission check (mdk#2258, mdk#2255). */
        val GUARDED =
            listOf(
                "inviteMembers",
                "inviteMembersDetailed",
                "inviteMembersWithInitialAdmins",
                "inviteMembersDetailedWithInitialAdmins",
                "inviteMembersWithPlan",
                "removeMembers",
                "removeMembersDetailed",
                "promoteAdmin",
                "promoteAdminDetailed",
                "demoteAdmin",
                "demoteAdminDetailed",
                "selfDemoteAdmin",
                "selfDemoteAdminDetailed",
                "enableGroupDisbanding",
                "enableAccountDevices",
                "disbandGroup",
                "updateAppComponent",
                "updateMessageRetention",
                "replaceEncryptedMediaBlobEndpoints",
                "updateGroupAvatarUrl",
                "updateGroupImage",
                "clearGroupImage",
                "updateGroupProfile",
            )

        val MEMBER_CHANGES =
            listOf(
                "inviteMembersDetailed",
                "inviteMembersDetailedWithInitialAdmins",
                "inviteMembersWithPlan",
                "removeMembersDetailed",
                "promoteAdminDetailed",
                "demoteAdminDetailed",
            )

        val GUARDED_CALL_REGEX = Regex("""(?<![.\w])(?:${GUARDED.joinToString("|")})\(""")

        val MEMBER_CHANGE_REGEX = Regex("""(?<![.\w])(?:${MEMBER_CHANGES.joinToString("|")})\(""")

        val STRING_LITERAL_REGEX = Regex("\"(?:\\\\.|[^\"\\\\])*\"")

        /** Maximum metadata header size; the callback's original body window remains unchanged. */
        const val HEADER_WINDOW = 32

        /** How far above a call its runGroupChange callback may open. */
        const val WINDOW = 8

        /** How far below a runGroupChange call its change could open the commit lock. */
        const val NESTED_WINDOW = 4

        /** Fewer matches than this means the gate stopped seeing the call sites. */
        const val MIN_CALLS = 15
    }
}
