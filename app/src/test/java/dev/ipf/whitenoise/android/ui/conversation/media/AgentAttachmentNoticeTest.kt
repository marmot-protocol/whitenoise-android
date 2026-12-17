package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.agent.AgentFilesIn
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAttachmentLimit
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentAttachmentNoticeTest {
    private val none = AgentAttachmentLimit("Pi", AgentFilesIn.None)
    private val images = AgentAttachmentLimit("Codex", AgentFilesIn.Images)
    private val any = AgentAttachmentLimit("Claude Code", AgentFilesIn.Any)

    /** No notice without staged files or without a reported capability. */

    @Test
    fun noWarningWhenThereAreNoFilesOrNoReportedCapabilities() {
        assertEquals(emptyList<AgentAttachmentLimit>(), agentsUnableToReadAttachments(listOf(none), 0, false))
        assertEquals(emptyList<AgentAttachmentLimit>(), agentsUnableToReadAttachments(emptyList(), 1, true))
    }

    /** Only agents that reject a staged file are named. */

    @Test
    fun warningOnlyNamesAgentsThatRejectAtLeastOneOfTheStagedFiles() {
        val limits = listOf(none, images, any)
        assertEquals(listOf(none), agentsUnableToReadAttachments(limits, 1, hasNonImage = false))
        assertEquals(listOf(none, images), agentsUnableToReadAttachments(limits, 1, hasNonImage = true))
        assertEquals(listOf(none, images), agentsUnableToReadAttachments(limits, 2, hasNonImage = true))
    }
}
