package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerExpansionStateRetentionTest {
    @Test
    fun stableAccountConversationLookupRetainsManualAndFullScreenChoices() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 3L)
        retention.update(ACCOUNT_A, GROUP_B, fullScreen(), draftGeneration = 8L)
        retention.update(ACCOUNT_B, GROUP_A, manual(180f), draftGeneration = 5L)
        assertEquals(manual(240f), retention.preferenceFor(ACCOUNT_A, GROUP_A))
        assertEquals(fullScreen(), retention.preferenceFor(ACCOUNT_A, GROUP_B))
        assertEquals(manual(180f), retention.preferenceFor(ACCOUNT_B, GROUP_A))
        assertNull(retention.preferenceFor(ACCOUNT_B, GROUP_B))
    }

    @Test
    fun clearingTextAdvancesTheDraftFenceWithoutResettingTheChoice() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 3L)
        retention.onDraftGenerationAdvanced(ACCOUNT_A, GROUP_A, draftGeneration = 4L)
        assertEquals(manual(240f), retention.preferenceFor(ACCOUNT_A, GROUP_A))
    }

    @Test
    fun acceptedSendPresentsAutomaticThenTerminalFailureRestoresTheOverride() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 3L)
        val revision = checkNotNull(retention.revisionFor(ACCOUNT_A, GROUP_A))
        assertTrue(retention.onSendAccepted(ACCOUNT_A, GROUP_A, 3L, revision))
        assertNull(retention.preferenceFor(ACCOUNT_A, GROUP_A))
        assertEquals(
            listOf(SavedComposerExpansion(ACCOUNT_A, GROUP_A, RetainedComposerExpansionMode.Manual, 240f)),
            retention.savedRecords(),
        )
        assertTrue(retention.onSendTerminalFailure(ACCOUNT_A, GROUP_A, 3L, revision))
        assertEquals(manual(240f), retention.preferenceFor(ACCOUNT_A, GROUP_A))
    }

    @Test
    fun durableAcceptanceDeletesOnlyTheCapturedDraftOverride() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, fullScreen(), draftGeneration = 3L)
        val revision = checkNotNull(retention.revisionFor(ACCOUNT_A, GROUP_A))
        retention.onSendAccepted(ACCOUNT_A, GROUP_A, 3L, revision)
        assertTrue(retention.onSendDurablyAccepted(ACCOUNT_A, GROUP_A, 3L, revision))
        assertNull(retention.preferenceFor(ACCOUNT_A, GROUP_A))
        assertTrue(retention.savedRecords().isEmpty())
    }

    @Test
    fun newerDraftOrResizeMakesEveryOldSendCallbackStale() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 3L)
        val oldRevision = checkNotNull(retention.revisionFor(ACCOUNT_A, GROUP_A))
        retention.onDraftGenerationAdvanced(ACCOUNT_A, GROUP_A, draftGeneration = 4L)
        retention.update(ACCOUNT_A, GROUP_A, manual(300f), draftGeneration = 4L)
        retention.update(ACCOUNT_A, GROUP_A, manual(180f), draftGeneration = 3L)
        assertFalse(retention.onSendAccepted(ACCOUNT_A, GROUP_A, 3L, oldRevision))
        assertFalse(retention.onSendDurablyAccepted(ACCOUNT_A, GROUP_A, 3L, oldRevision))
        assertFalse(retention.onSendTerminalFailure(ACCOUNT_A, GROUP_A, 3L, oldRevision))
        assertEquals(manual(300f), retention.preferenceFor(ACCOUNT_A, GROUP_A))
    }

    @Test
    fun typingAfterOptimisticAcceptanceStartsAFreshAutomaticDraft() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 3L)
        val revision = checkNotNull(retention.revisionFor(ACCOUNT_A, GROUP_A))
        retention.onSendAccepted(ACCOUNT_A, GROUP_A, 3L, revision)
        retention.onDraftGenerationAdvanced(ACCOUNT_A, GROUP_A, draftGeneration = 4L)
        assertNull(retention.preferenceFor(ACCOUNT_A, GROUP_A))
        assertFalse(retention.onSendTerminalFailure(ACCOUNT_A, GROUP_A, 3L, revision))
    }

    @Test
    fun automaticToggleAndExplicitLifecycleRemovalDeleteOnlyTheirOwner() {
        val retention = ComposerExpansionStateRetention()
        retention.update(ACCOUNT_A, GROUP_A, manual(240f), draftGeneration = 1L)
        retention.update(ACCOUNT_A, GROUP_B, fullScreen(), draftGeneration = 1L)
        retention.update(ACCOUNT_B, GROUP_A, manual(180f), draftGeneration = 1L)
        retention.update(ACCOUNT_A, GROUP_A, preference = null, draftGeneration = 1L)
        retention.removeGroup(ACCOUNT_A, GROUP_B)
        assertNull(retention.preferenceFor(ACCOUNT_A, GROUP_A))
        assertNull(retention.preferenceFor(ACCOUNT_A, GROUP_B))
        assertEquals(manual(180f), retention.preferenceFor(ACCOUNT_B, GROUP_A))
        retention.removeAccount(ACCOUNT_B)
        assertNull(retention.preferenceFor(ACCOUNT_B, GROUP_A))
    }

    @Test
    fun savedStateRestoresOnlyValidatedBoundedUiRecords() {
        val source = ComposerExpansionStateRetention(maxRecords = 2)
        source.update(ACCOUNT_A, GROUP_A, manual(200f), draftGeneration = 1L)
        source.update(ACCOUNT_A, GROUP_B, fullScreen(), draftGeneration = 1L)
        source.update(ACCOUNT_B, GROUP_A, manual(300f), draftGeneration = 1L)
        val saved =
            source.savedRecords() +
                SavedComposerExpansion("", GROUP_A, RetainedComposerExpansionMode.FullScreen, null) +
                SavedComposerExpansion(ACCOUNT_A, "", RetainedComposerExpansionMode.Manual, 200f) +
                SavedComposerExpansion(ACCOUNT_A, "bad-height", RetainedComposerExpansionMode.Manual, Float.NaN)
        val restored = ComposerExpansionStateRetention(maxRecords = 2)
        restored.restoreIfEmpty(saved)
        assertNull(restored.preferenceFor(ACCOUNT_A, GROUP_A))
        assertEquals(fullScreen(), restored.preferenceFor(ACCOUNT_A, GROUP_B))
        assertEquals(manual(300f), restored.preferenceFor(ACCOUNT_B, GROUP_A))
        assertEquals(2, restored.savedRecords().size)
    }

    private fun manual(heightDp: Float) = RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, heightDp)

    private fun fullScreen() = RetainedComposerExpansion(RetainedComposerExpansionMode.FullScreen, null)

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val GROUP_A = "group-a"
        const val GROUP_B = "group-b"
    }
}
