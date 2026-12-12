package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertTrue
import org.junit.Test

private const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"

/** Static ownership checks guarding the AppState integration boundaries for issue #2453. */
class NotificationFirstPostContentWiringTest {
    @Test
    fun firstPostUsesOneCoordinatorForTheCompleteLocalContentValue() {
        val source = contentSource()
        val process = source.functionBody("processNotificationUpdate")
        val resolve = source.functionBody("resolveNotificationFirstPost")
        val coordinator =
            appModuleSource("$STATE_DIR/AppState.kt")
                .substringAfter("internal val notificationFirstPostContentCoordinator", "")
                .substringBefore("internal val notificationContentResolution", "")
        val show =
            source.section(
                "private suspend fun WhiteNoiseAppState.showInitialNotificationUpdate",
                "private suspend fun WhiteNoiseAppState.showRedactedNotificationUpdate",
            )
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

    @Test
    fun lateContentCorrectionRunsBeforeAvatarWorkAndKeepsOneWrite() {
        val source = contentSource()
        val enrichment =
            source.section(
                "private suspend fun WhiteNoiseAppState.enrichPostedNotificationUpdate",
                "private suspend fun WhiteNoiseAppState.enrichResolvedNotificationUpdate",
            )
        val routing =
            source.section(
                "private suspend fun WhiteNoiseAppState.enrichResolvedNotificationUpdate",
                "private suspend fun WhiteNoiseAppState.postNotificationContentCorrection",
            )
        val contentCorrection =
            source.section("private suspend fun WhiteNoiseAppState.postNotificationContentCorrection", "/**")
        val lateResolve = "notificationContentResolution.firstPost.resolve(candidate, localOnly = false)"
        assertTrue("late text must resolve before routing correction work", enrichment.indexOf(lateResolve) >= 0)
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
            listOf(
                "notificationLateCorrectionPlan(",
                "NotificationLateCorrectionPlan.Content",
                "postNotificationContentCorrection",
                "NotificationLateCorrectionOutcome.Unchanged",
            ).all(routing::contains),
        )
        assertTrue(
            "the post-deadline content resolver must run even after a fast local first draw",
            "firstPost.content ?:" !in enrichment && lateResolve in enrichment,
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

    @Test
    fun notificationWritesCarryBothLifecycleAndAccountCacheGenerations() {
        val source = contentSource()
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

    @Test
    fun inviteProfileRefreshSharesThePostCorrectionPermitAndGenerationFences() {
        val initialPost = contentSource().functionBody("rememberPostedGroupInvite")
        val refreshSource = appModuleSource("$STATE_DIR/InviteNameRefresh.kt")
        val inviteRefresh = refreshSource.functionBody("refresh")
        val invitePost = refreshSource.functionBody("postCorrection")
        val inviteWrite = refreshSource.functionBody("refreshActiveInviteNotificationIdentity")
        val enrichmentFence =
            refreshSource.section("override fun isEnrichmentAllowed(", "override fun isInviteCardActive(")
        assertTrue(
            "the invite store must retain the same correction permit and post generations",
            listOf(
                "lateCorrectionPermit = firstPost.lateCorrectionPermit",
                "postEpoch = firstPost.epoch",
                "accountCacheEpoch = firstPost.accountCacheEpoch",
            ).all(initialPost::contains),
        )
        assertTrue(
            "profile-driven invite correction must await the shared slot and re-check both generations",
            "candidate.lateCorrectionPermit.acquire()" in inviteRefresh &&
                "postEpoch = candidate.postEpoch" in invitePost &&
                "accountCacheEpoch = candidate.accountCacheEpoch" in invitePost &&
                "host.isEnrichmentAllowed(" in inviteRefresh,
        )
        val writeChecks = listOf("isNotificationEnrichmentAllowed(", "postEpoch,", "accountCacheEpoch,")
        assertTrue(
            "the owner's enrichment fence and the final presenter fence must both check the captured generations",
            "isNotificationEnrichmentAllowed(update, postEpoch, accountCacheEpoch, engineMuted)" in enrichmentFence &&
                writeChecks.all(inviteWrite::contains),
        )
    }

    @Test
    fun readyAvatarSnapshotReachesBothWritesWithoutRemoteLoading() {
        val source = contentSource()
        val firstPost =
            source.section(
                "private suspend fun WhiteNoiseAppState.showInitialNotificationUpdate",
                "private suspend fun WhiteNoiseAppState.showRedactedNotificationUpdate",
            )
        val latePost = source.functionBody("postNotificationLateCorrection")
        for (post in listOf(firstPost, latePost)) {
            assertTrue("conversationAvatarBitmap = firstPost.avatars.conversationBitmap(useDirectLayout)" in post)
            assertTrue("senderAvatarBitmap = firstPost.avatars.senderAvatarBitmap" in post)
        }
        assertTrue("postNotificationAvatarCorrection" !in source)
        assertTrue("postNotificationAvatarCorrection" !in appModuleSource("$STATE_DIR/AppState.kt"))
    }

    private fun contentSource(): String = appModuleSource("$STATE_DIR/AppStateNotificationContent.kt")

    private fun String.section(
        after: String,
        before: String,
    ): String = substringAfter(after).substringBefore(before)
}
