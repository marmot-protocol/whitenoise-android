package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertTrue
import org.junit.Test

private const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"

/** Static ownership checks guarding the AppState integration boundaries for issue #2453. */
class NotificationFirstPostContentWiringTest {
    /** Keeps title, sender, Markdown, system text, and media under one coordinator call. */
    @Test
    fun firstPostUsesOneCoordinatorForTheCompleteLocalContentValue() {
        val source = notificationContentSource()
        val process = source.functionBody("processNotificationUpdate")
        val resolve = source.functionBody("resolveNotificationFirstPost")
        val coordinator =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
                .substringAfter("internal val notificationFirstPostContentCoordinator", missingDelimiterValue = "")
                .substringBefore("internal val notificationContentResolution", missingDelimiterValue = "")
        val show =
            source
                .substringAfter("private suspend fun WhiteNoiseAppState.showInitialNotificationUpdate")
                .substringBefore("private suspend fun WhiteNoiseAppState.showRedactedNotificationUpdate")

        assertTrue(
            "the first draw must put the complete local projection under one deadline",
            "resolveNotificationFirstPost(" in process &&
                "SystemClock::elapsedRealtime" in coordinator &&
                "val stage = notificationFirstPostContentCoordinator.startStage()" in resolve &&
                "notificationFirstPostContentCoordinator.resolve(stage)" in resolve &&
                "stageStartedAtElapsedMs = stage.startedAtElapsedMillis" in resolve &&
                "notificationContentResolution.firstPost.resolve(update, localOnly = true)" in resolve &&
                process.indexOf("resolveNotificationFirstPost(") <
                process.indexOf("postInitialNotificationUpdate(update, firstPost, receivedAtElapsedMs)"),
        )
        assertTrue(
            "every resolved field must reach the initial presenter call",
            listOf(
                "conversationTitleOverride = firstPost.content?.conversationTitle",
                "senderNameOverride = firstPost.content?.senderName",
                "previewTextOverride = firstPost.content?.previewText",
                "reactedToPreviewOverride = verifiedReactionPreview(candidate, firstPost.content?.reactedToPreview)",
                "recipientAccountSubtext = firstPost.content?.recipientAccountSubtext",
            ).all(show::contains),
        )
    }

    /**
     * Requires content correction to consume the shared permit before avatar work, the avatar prewarm to run inside
     * that permit after any correction, and the late-picture refresh it feeds to run only after the permit is
     * released, under the late-correction fences (#3311).
     */
    @Test
    fun lateContentCorrectionRunsBeforeAvatarWorkAndKeepsOneWrite() {
        val source = notificationContentSource()
        val enrichment =
            source
                .substringAfter("private suspend fun WhiteNoiseAppState.enrichPostedNotificationUpdate")
                .substringBefore("private suspend fun WhiteNoiseAppState.enrichResolvedNotificationUpdate")
        val routing =
            source
                .substringAfter("private suspend fun WhiteNoiseAppState.enrichResolvedNotificationUpdate")
                .substringBefore("private suspend fun WhiteNoiseAppState.postNotificationContentCorrection")
        val contentCorrection =
            source
                .substringAfter("private suspend fun WhiteNoiseAppState.postNotificationContentCorrection")
                .substringBefore("/**")
        val firstResolve =
            enrichment.indexOf("notificationContentResolution.firstPost.resolve(candidate, localOnly = false)")

        assertTrue("late text must resolve before routing correction work", firstResolve >= 0)
        assertTrue(
            "a changed-content correction must post before prewarming future avatars",
            routing.indexOf("postNotificationContentCorrection(update, firstPost, content)") in
                0 until routing.indexOf("prepareLateNotificationIdentity("),
        )
        assertTrue(
            "the correction writes its text through the one late-correction owner",
            "postNotificationLateCorrection(update, firstPost, content)" in contentCorrection,
        )
        assertTrue(
            "the correction plan must choose content over an avatar rewrite",
            "notificationLateCorrectionPlan(" in routing &&
                "NotificationLateCorrectionPlan.Content" in routing &&
                "postNotificationContentCorrection" in routing &&
                "NotificationLateCorrectionOutcome.Unchanged" in routing,
        )
        assertTrue(
            "the post-deadline content resolver must run even after a fast local first draw",
            "firstPost.content ?:" !in enrichment &&
                "notificationContentResolution.firstPost.resolve(candidate, localOnly = false)" in enrichment,
        )
        val pictureRefresh = source.functionBody("refreshLateNotificationIdentity")
        assertTrue(
            "the late-picture refresh keeps the late-correction fences",
            "isNotificationEnrichmentAllowed(update, firstPost)" in pictureRefresh &&
                "refreshLateIdentityImage(" in pictureRefresh,
        )
        val schedule = source.functionBody("scheduleNotificationEnrichment")
        val permitStart = schedule.indexOf("notificationEnrichmentGate.withPermit")
        val permit = schedule.kotlinBlockFrom(permitStart, "enrichment permit", searchForOpening = true)
        assertTrue(
            "the late-picture refresh runs after the enrichment permit is released",
            "refreshLateNotificationIdentity(" !in permit &&
                schedule.indexOf("refreshLateNotificationIdentity(") > permitStart + permit.length,
        )
    }

    /** Ensures every late write carries lifecycle and account-cache generations. */
    @Test
    fun notificationWritesCarryBothLifecycleAndAccountCacheGenerations() {
        val source = notificationContentSource()
        val process = source.functionBody("processNotificationUpdate")
        val resolve = source.functionBody("resolveNotificationFirstPost")
        val eligibility =
            appModuleSource("$STATE_DIR/AppStateNotificationPostEligibility.kt")
                .functionBody("isNotificationGenerationPostAllowed")

        assertTrue(
            "typed receipt must capture both invalidation lifetimes before local resolution",
            "val postEpoch = notificationPostEpoch.capture()" in process &&
                "val accountCacheEpoch = profileCacheLifetime.capture()" in process &&
                process.indexOf("val accountCacheEpoch = profileCacheLifetime.capture()") <
                process.indexOf("resolveNotificationFirstPost(") &&
                "accountCacheEpoch = accountCacheEpoch" in resolve,
        )
        assertTrue(
            "every initial and late write must reject an account-cache lifetime change",
            "notificationPostEpoch.isCurrent(postEpoch)" in eligibility &&
                "profileCacheLifetime.isCurrent(accountCacheEpoch)" in eligibility,
        )
    }

    /** Keeps invite identity refresh inside the same correction and staleness fences. */
    @Test
    fun inviteProfileRefreshSharesThePostCorrectionPermitAndGenerationFences() {
        val source = notificationContentSource()
        val initialPost = source.functionBody("rememberPostedGroupInvite")
        val refreshSource = appModuleSource("$STATE_DIR/InviteNameRefresh.kt")
        val inviteRefresh = refreshSource.functionBody("refresh")
        val invitePost = refreshSource.functionBody("postCorrection")
        val inviteWrite = refreshSource.functionBody("refreshActiveInviteNotificationIdentity")
        val enrichmentFence =
            refreshSource
                .substringAfter("override fun isEnrichmentAllowed(")
                .substringBefore("override fun isInviteCardActive(")

        assertTrue(
            "the invite store must retain the same correction permit and post generations",
            "lateCorrectionPermit = firstPost.lateCorrectionPermit" in initialPost &&
                "postEpoch = firstPost.epoch" in initialPost &&
                "accountCacheEpoch = firstPost.accountCacheEpoch" in initialPost,
        )
        assertTrue(
            "profile-driven invite correction must await the shared slot and re-check both generations",
            "candidate.lateCorrectionPermit.acquire()" in inviteRefresh &&
                "postEpoch = candidate.postEpoch" in invitePost &&
                "accountCacheEpoch = candidate.accountCacheEpoch" in invitePost &&
                "host.isEnrichmentAllowed(" in inviteRefresh,
        )
        assertTrue(
            "the owner's enrichment fence and the final presenter fence must both check the captured generations",
            "isNotificationEnrichmentAllowed(update, postEpoch, accountCacheEpoch, engineMuted)" in enrichmentFence &&
                "isNotificationEnrichmentAllowed(" in inviteWrite &&
                "postEpoch," in inviteWrite &&
                "accountCacheEpoch," in inviteWrite,
        )
    }

    /** Initial and corrected text share the exact first-card imagery without a cosmetic rewrite. */
    @Test
    fun readyAvatarSnapshotReachesBothWritesWithoutRemoteLoading() {
        val source = notificationContentSource()
        val firstPost =
            source
                .substringAfter("private suspend fun WhiteNoiseAppState.showInitialNotificationUpdate")
                .substringBefore("private suspend fun WhiteNoiseAppState.showRedactedNotificationUpdate")
        val latePost = source.functionBody("postNotificationLateCorrection")
        for (post in listOf(firstPost, latePost)) {
            assertTrue("conversationAvatarBitmap = firstPost.avatars.conversationBitmap(useDirectLayout)" in post)
            assertTrue("senderAvatarBitmap = firstPost.avatars.senderAvatarBitmap" in post)
        }
        assertTrue("postNotificationAvatarCorrection" !in source)
        assertTrue(
            "postNotificationAvatarCorrection" !in
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        )
    }

    /** Locates the AppState notification content source from Gradle's module working directory. */
    private fun notificationContentSource(): String = appModuleSource("$STATE_DIR/AppStateNotificationContent.kt")
}
