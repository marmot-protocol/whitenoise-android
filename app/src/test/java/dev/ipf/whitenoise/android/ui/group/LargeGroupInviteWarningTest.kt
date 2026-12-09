package dev.ipf.whitenoise.android.ui.group

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LargeGroupInviteWarningTest {
    /** Covers the boundary cases required by the issue without relying on UI state. */
    @Test fun thresholdCasesUseTheAuthoritativeRosterAndStagedRecipients() {
        assertEquals(1000, LARGE_GROUP_INVITE_WARNING_THRESHOLD)
        assertFalse(projection(existing = 50, selected = listOf("new-a")).shouldWarn)
        assertFalse(projection(existing = 998, selected = listOf("new-a")).shouldWarn)
        assertTrue(projection(existing = 999, selected = listOf("new-a")).shouldWarn)
        assertTrue(projection(existing = 999, selected = listOf("new-a", "new-b")).shouldWarn)
        assertTrue(projection(existing = 1000).shouldWarn)
        assertTrue(projection(existing = 1000, selected = listOf("new-a")).shouldWarn)
    }

    /** Proves normalization prevents existing, pending, and repeated staged identities from being counted twice. */
    @Test fun existingPendingSelectedAndActiveMembersAreCountedOnce() {
        val result =
            largeGroupInviteProjection(
                rosterReady = true,
                authoritativeMemberIds = memberIds(998) + "EXISTING",
                activeAccountIdHex = "MEMBER-0",
                pendingInviteMemberIds = listOf("pending", "PENDING", "existing"),
                stagedRecipientIds = listOf("new-a", "NEW-A", "pending", "existing"),
            )
        assertEquals(1001, result?.memberCount)
        assertTrue(result?.shouldWarn == true)
    }

    /** Ensures the active account contributes to the projection when an incomplete roster omits it. */
    @Test fun activeAccountIsIncludedWhenTheRosterDoesNotContainIt() {
        val result =
            largeGroupInviteProjection(
                rosterReady = true,
                authoritativeMemberIds = memberIds(998),
                activeAccountIdHex = "self",
                pendingInviteMemberIds = emptyList(),
                stagedRecipientIds = listOf("new-a"),
            )
        assertEquals(1000, result?.memberCount)
        assertTrue(result?.shouldWarn == true)
    }

    /** Rejects a projection until the controller has supplied an authoritative roster. */
    @Test fun unresolvedRosterNeverProducesAMisleadingCount() {
        assertNull(
            largeGroupInviteProjection(
                rosterReady = false,
                authoritativeMemberIds = memberIds(1000),
                activeAccountIdHex = "member-0",
                pendingInviteMemberIds = listOf("pending"),
                stagedRecipientIds = listOf("new-a"),
            ),
        )
    }

    /** Builds a standard authoritative projection for concise threshold assertions. */
    private fun projection(
        existing: Int,
        selected: List<String> = emptyList(),
    ): LargeGroupInviteProjection =
        checkNotNull(
            largeGroupInviteProjection(
                rosterReady = true,
                authoritativeMemberIds = memberIds(existing),
                activeAccountIdHex = "member-0",
                pendingInviteMemberIds = emptyList(),
                stagedRecipientIds = selected,
            ),
        )

    /** Generates stable unique member identities for projection fixtures. */
    private fun memberIds(count: Int): List<String> = List(count) { index -> "member-$index" }

    /** Every maintained translation names the same boundary used by the warning and confirmation. */
    @Test fun warningAndConfirmationCopyMatchTheThresholdInEveryLocale() {
        val resDir = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val keys = setOf("large_group_invite_warning_message", "large_group_invite_confirm_message")
        val parser =
            DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
        val locales =
            resDir.listFiles().orEmpty().filter {
                it.isDirectory && it.name.startsWith("values") && File(it, "strings.xml").isFile
            }
        assertTrue("No maintained string resources found", locales.isNotEmpty())
        locales.forEach { locale ->
            val strings = parser.newDocumentBuilder().parse(File(locale, "strings.xml")).getElementsByTagName("string")
            val found = mutableSetOf<String>()
            for (index in 0 until strings.length) {
                val node = strings.item(index)
                val key = node.attributes.getNamedItem("name").nodeValue
                if (key in keys) {
                    found += key
                    val numbers = Regex("\\d+").findAll(node.textContent).map { it.value }.toList()
                    assertEquals(
                        "${locale.name}/$key",
                        listOf(LARGE_GROUP_INVITE_WARNING_THRESHOLD.toString()),
                        numbers,
                    )
                }
            }
            assertEquals("${locale.name} omits warning copy", keys, found)
        }
    }
}
