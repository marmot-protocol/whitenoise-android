package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #3323: every platform write of message content honors the current content invalidation, and
 * live rewrites and grouping never act on a retired payload. Behavioral coverage of each existing write, entry stamp
 * and removal source lives in NotificationContentRetractionTest, NotificationDeletedContentTest,
 * NotificationReactionRemovalRaceTest and NotificationStaleContentSnapshotTest; this gate fails when a new write path
 * bypasses the fence.
 */
class DeletedNotificationContentCoverageTest {
    /** Every content write rechecks the generation fence that carries the removal mark. */
    @Test
    fun everyCardWriteRechecksTheContentFence() {
        val content = source("state/AppStateNotificationContent.kt")
        val source = source("state/AppState.kt") + content + source("state/InviteNameRefresh.kt")
        val shows = callArguments(source, "localNotificationPresenter.show(")
        val refreshes = callArguments(source, "localNotificationPresenter.refreshLateIdentityImage(")
        assertTrue("expected the initial, redacted, enrichment and invite-name writes", shows.size >= 4)
        assertTrue("expected a late picture write", refreshes.isNotEmpty())
        val writes = shows.map { it to "isPostStillAllowed" } + refreshes.map { it to "isRefreshCurrent" }
        writes.forEach { (arguments, callback) ->
            assertTrue(
                "every card write must recheck the content fence in $callback: $arguments",
                hasFinalWriteFence(arguments, callback),
            )
        }
    }

    /** Guard names in unrelated values cannot hide a missing or unfenced final-write callback. */
    @Test
    fun onlyTheFinalWriteCallbackCanSatisfyTheFenceGate() {
        val callbacks =
            listOf(
                "isPostStillAllowed" to "isNotificationGenerationPostAllowed",
                "isRefreshCurrent" to "isNotificationEnrichmentAllowed",
            )
        callbacks.forEach { (callback, guard) ->
            val unrelated = "previewTextOverride = $guard(update)"
            assertFalse(hasFinalWriteFence("($unrelated, $callback = { true })", callback))
            assertFalse(hasFinalWriteFence("($unrelated)", callback))
            assertTrue(hasFinalWriteFence("($callback = { $guard(update) })", callback))
        }
    }

    /** Live rewrites and grouping act only on a payload no content reconciliation has retired. */
    @Test
    fun liveRewritesAndGroupingRequireTheCurrentPayload() {
        val liveWrite =
            source("notifications/NotificationCardPublisher.kt")
                .substringAfter("private fun notificationWriteIsLive(")
                .substringBefore("fun canPublishPreviewShortcut(")
        assertTrue("ConversationCardPostedRegistry.isCurrentPayload(" in liveWrite)
        val grouping = source("notifications/NotificationGroupReconciler.kt")
        assertTrue("canAdoptLegacyPayload(live)" in grouping)
        assertTrue(
            "ConversationCardPostedRegistry.isCurrentPayload(" in
                grouping
                    .substringAfter("private fun canAdoptLegacyPayload(")
                    .substringBefore("private fun legacyCardBuilder("),
        )
    }

    /** Rewriting a card after dropping its newest message rebuilds its signed contentIntent for newestKeptId. */
    @Test
    fun contentReconcilerRebuildsContentIntentWhenNewestKeptMessageChanges() {
        val reconciler = source("notifications/ConversationNotificationContentReconciler.kt")
        val rewrite = reconciler.substringAfter("private fun rewriteWithEntries(")
        assertTrue(
            "reconciler must rebuild contentIntent when newestKeptId changes",
            "builder.setContentIntent(" in rewrite &&
                "interactions.conversationPendingIntentForTarget(" in rewrite,
        )
    }

    /** The source file under the app's main package. */
    private fun source(relative: String): String =
        listOf("src/main", "app/src/main")
            .map { "$it/java/dev/ipf/whitenoise/android/$relative" }
            .map(::File)
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("Missing $relative")

    /** The argument list of every call to [call] in [source]. */
    private fun callArguments(
        source: String,
        call: String,
    ): List<String> =
        Regex(Regex.escape(call))
            .findAll(source)
            .map { match ->
                val open = match.range.last
                source.substring(open, matchingClose(source, open, '(', ')') + 1)
            }.toList()

    /** Requires the fence inside the presenter's chosen callback, rather than another value in the call. */
    private fun hasFinalWriteFence(
        arguments: String,
        callback: String,
    ): Boolean {
        val opening =
            Regex("""\b${Regex.escape(callback)}\s*=\s*\{""").find(arguments)?.range?.last ?: return false
        val body = arguments.substring(opening, matchingClose(arguments, opening, '{', '}') + 1)
        return "isNotificationEnrichmentAllowed(" in body ||
            (callback == "isPostStillAllowed" && "isNotificationGenerationPostAllowed(" in body)
    }

    /** The index of the bracket closing the one at [open]. */
    private fun matchingClose(
        source: String,
        open: Int,
        opening: Char,
        closing: Char,
    ): Int {
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                opening -> depth++
                closing -> if (--depth == 0) return index
            }
        }
        error("Unbalanced $opening at $open")
    }
}
