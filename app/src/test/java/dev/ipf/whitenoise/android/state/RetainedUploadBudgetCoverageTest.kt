package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for the retained-upload memory budget (#4907): every retained conversation's in-memory upload
 * bytes count against one process-wide cap, an overflow moves settled sends into private files before anything is
 * evicted, nothing a job or MDK still owns is released, and a send holding intake resources is never evicted.
 *
 * The behavior is proven by [RetainedUploadBudgetTest] and [RetainedUploadSpillRetryTest]; this gate pins the
 * wiring those tests cannot reach: that no retained-upload queue exists outside the budget, that the app builds
 * the budget with the real in-flight registry and file spiller, and that every release path asks who owns the send.
 */
class RetainedUploadBudgetCoverageTest {
    @Test
    fun processCapIsTwoConversationQueuesAndEachConversationKeepsItsCap() {
        assertEquals(32L * 1024 * 1024, ConversationController.MEDIA_RETAINED_MAX_BYTES)
        assertEquals(2L * ConversationController.MEDIA_RETAINED_MAX_BYTES, RETAINED_UPLOADS_PROCESS_MAX_BYTES)
        val defaults = RetainedUploadLimits()
        assertEquals(RETAINED_UPLOADS_PROCESS_MAX_BYTES, defaults.processMaxBytes)
        assertEquals(ConversationController.MEDIA_RETAINED_MAX_BYTES, defaults.conversationMaxBytes)
    }

    @Test
    fun everyRetainedUploadQueueReportsItsPutsToTheSharedBudget() {
        val queues =
            mainSources()
                .filter { RETAINED_QUEUE.containsMatchIn(it.second) }
                .map { it.first }
        assertEquals(
            "retained upload queues are created only by RetainedConversationStates, inside the budget",
            listOf("RetainedConversationStates.kt"),
            queues,
        )
        val states = appModuleSource("$STATE/RetainedConversationStates.kt")
        val queue = states.substring(RETAINED_QUEUE.find(states)!!.range.first)
        assertTrue(
            "the queue itself never evicts on put; the budget spills first",
            "maxBytes = Long.MAX_VALUE" in queue.substringBefore("onPut"),
        )
        assertTrue(
            "each put hands its slot to the shared budget",
            Regex("""onPut\s*=\s*\{\s*key\s*->\s*uploadBudget\.enforce\(added\s*=\s*conversationKey\s+to\s+key\)""")
                .containsMatchIn(queue),
        )
        assertTrue(
            "one budget serves every retained conversation",
            SHARED_BUDGET.containsMatchIn(states),
        )
        assertTrue(
            "a settled upload lets the budget release what its job no longer protects",
            "uploadBudget.enforce()" in states.functionBody("prune"),
        )
    }

    @Test
    fun appBuildsTheBudgetWithTheInFlightRegistryAndTheFileSpiller() {
        assertTrue(
            "the app's retained states come from the factory that wires the budget",
            Regex("""retainedConversationStates\s*=\s*newRetainedConversationStates\([^)]*inFlightMediaUploads""")
                .containsMatchIn(appModuleSource("$STATE/AppState.kt")),
        )
        // The factory has an expression body, so take its text up to the next declaration's KDoc.
        val factory =
            appModuleSource("$STATE/RetainedUploadSpill.kt")
                .substringAfter("fun WhiteNoiseAppState.newRetainedConversationStates(")
                .substringBefore("\n/**")
        assertTrue("isInFlight = inFlight::tracks" in factory)
        assertTrue("spiller = stagedFileUploadSpiller()" in factory)
    }

    @Test
    fun everyReleaseAsksWhoOwnsTheSendFirst() {
        val budget = appModuleSource("$STATE/RetainedUploadBudget.kt")
        val releasable = budget.functionBody("isReleasable")
        OWNERSHIP_GUARDS.forEach { guard -> assertTrue("isReleasable checks $guard", guard in releasable) }
        val reduce = budget.functionBody("reduce")
        assertTrue(
            "spill and eviction candidates are only releasable sends other than the one just queued",
            Regex("""val releasable\s*=\s*held\.filter\s*\{[^}]*it\.slot != added && isReleasable\(it\)""")
                .containsMatchIn(reduce),
        )
        assertTrue(
            "a send holding intake resources may spill but is never evicted",
            Regex("""val toEvict\s*=\s*\w+\.filter\s*\{\s*!it\.upload\.holdsSource\s*\}""").containsMatchIn(reduce),
        )
        assertEquals("the budget evicts only from reduce", 1, Regex("""uploads\.remove\(""").findAll(budget).count())
        assertTrue("uploads.remove(" in reduce)
        assertTrue(
            "a spill is adopted only while the send is still releasable",
            "isReleasable(held)" in budget.functionBody("finishSpill"),
        )
    }

    private fun mainSources(): List<Pair<String, String>> =
        appModuleFile("src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.name to it.readText() }
            .toList()

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        val SHARED_BUDGET = Regex("""ConversationSendState\(key,\s*closeStagedUploadSource,\s*uploadBudget\)""")
        val OWNERSHIP_GUARDS =
            listOf(
                "!limits.isInFlight(",
                "upload.localAcceptance == null",
                "!upload.acceptedPending",
            )
        val RETAINED_QUEUE = Regex("""ByteSizeLruCache<\s*String\s*,\s*RetainedMediaUpload\s*>\s*\(""")
    }
}
