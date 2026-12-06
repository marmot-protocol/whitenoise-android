package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.kotlinFunctionBody
import dev.ipf.whitenoise.android.chatsControllerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression coverage for the local-ready account-switch boundary.
 *
 * Behavior tests own most of this boundary: `AccountSwitchPerformanceIntegrationTest` and
 * `AccountSwitchFirstFrameDurableAvatarTest` (generation, cache clear, presented rows and profile seeds),
 * `QuickAccountSwitchFirstFrameAvatarTest` (top-bar seeds), `ChatListConnectionStateTest` (catch-up sharing),
 * `ProfileSwitcherNativeDeliveryTest` (selection completion) and `AppPerformanceTraceTest` (switch trace stages). The
 * source checks below stay because no behavior test fails when their production hop is broken, on every path they
 * guard.
 */
class AccountSwitchLocalSnapshotOrderingTest {
    /** Profile seeds keep direct peers plus only the visible other accounts, excluding the target and overflow. */
    @Test
    fun profileSeedSetIncludesEveryVisibleOtherAccountAndExcludesOverflow() {
        val accounts =
            (1..6).map { index ->
                AccountSummaryFfi(
                    label = "account-$index",
                    accountIdHex = "id-$index",
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                )
            }

        val seeds =
            accountSwitchProfileSeedIds(
                directPeerIds = listOf("peer", "ID-1"),
                accounts = accounts,
                targetAccountRef = "account-2",
            )

        assertEquals(
            listOf("peer", "ID-1", "id-3", "id-4"),
            seeds,
        )
        assertEquals(MAX_TOP_BAR_OTHER_ACCOUNTS + 1, seeds.size)
    }

    /**
     * The bind draws its local state before relay catch-up: the seeded list and the first local frame draw before
     * catch-up starts, member rosters are seeded before the list stops loading, and a late group snapshot is
     * fenced. JVM tests have no frame clock, so none of them fails when these hops move.
     */
    @Test
    fun bindDrawsLocalStateBeforeCatchUp() {
        val body = controllersSource().readText().kotlinFunctionBody("bind")
        val retryLoop = body.indexOf("while (coroutineContext.isActive")
        val catchUpGate = body.indexOf("val catchUpGate = ChatListCatchUpGate()")
        val seededSnapshot = body.indexOf("val seededLocalSnapshot")
        val seededRenderFrame = body.indexOf("awaitRenderedChatListFrame()", startIndex = seededSnapshot)
        val seededTrace = body.indexOf("recordAccountSwitchLocalSnapshotRendered", startIndex = seededSnapshot)
        val seededCatchUp = body.indexOf("appState.launchCatchUpAccounts()", startIndex = seededRenderFrame)
        val seededRecompute =
            body.indexOf(
                "recompute(scheduleBackgroundEnrichment = false)",
                startIndex = seededCatchUp,
            )
        val capturedEpoch = body.indexOf("val epoch = bindEpoch")
        val firstSnapshot = body.indexOf("liveSubscriptions.openFolderSource(")
        val secondSnapshot = body.indexOf("chatStream.snapshot()")
        val groupSnapshotFence = body.indexOf("if (!isActiveBindEpoch(epoch)) break", startIndex = secondSnapshot)
        val memberProjection = body.indexOf("seedInitialMemberIdProjection(accountRef, epoch)")
        val publishReady = body.indexOf("isLoading = false", startIndex = secondSnapshot)
        val renderFrame = body.indexOf("awaitRenderedChatListFrame()", startIndex = publishReady)
        val renderedTrace = body.indexOf("recordAccountSwitchLocalSnapshotRendered", startIndex = renderFrame)
        val catchUp = body.indexOf("connectionOwner.launchCatchUp()", startIndex = renderFrame)
        val initialValidation = body.indexOf("connectionOwner.beginSubscriptionValidation")
        val retryAttempt = body.indexOf("connectionOwner.beginSessionAttempt", startIndex = initialValidation)

        assertTrue(
            "the catch-up gate must be scoped to the bind rather than a retry iteration",
            catchUpGate in 0..<retryLoop,
        )
        assertEquals(
            "local subscription reopening must not launch another full catch-up",
            1,
            Regex("connectionOwner\\.launchCatchUp\\(\\)").findAll(body).count(),
        )
        assertTrue("the seeded target list must draw before its catch-up starts", seededCatchUp > seededRenderFrame)
        assertTrue(
            "the seeded first-frame trace follows the seeded frame and precedes its catch-up",
            seededTrace in seededRenderFrame..<seededCatchUp,
        )
        assertTrue(
            "deferred rosters must wait for the batched live hydration instead of starting an N-call fan-out",
            seededRecompute > seededCatchUp,
        )
        assertTrue(
            "the bind epoch must be captured before the first native read",
            capturedEpoch in 0 until firstSnapshot,
        )
        assertTrue(
            "a late group snapshot must be fenced before membership hydration",
            groupSnapshotFence in (secondSnapshot + 1)..<memberProjection,
        )
        assertTrue("member-derived UI must be ready before the first visible frame", publishReady > memberProjection)
        assertTrue("the local snapshot must get a rendered frame before catch-up", renderFrame > publishReady)
        assertTrue("the first-frame trace follows the rendered frame", renderedTrace in renderFrame..<catchUp)
        assertTrue("the first UI projection bind must validate without presenting a retry", initialValidation >= 0)
        assertTrue("only a later subscription iteration may present Connecting", retryAttempt > initialValidation)
    }

    /**
     * The preload runs the plan it computed, rechecks its request after every suspending read, defers full groups,
     * and a missing local projection leaves the target's unread unknown. Removing every request check together still
     * passes the switch tests, so these stay as source checks.
     */
    @Test
    fun activationPreloadFollowsItsPlanAndFencesEachRead() {
        val preload = accountSwitchPreloadSource().readText()
        val projection = preload.kotlinFunctionBody("projectActivation")
        val body = preload.kotlinFunctionBody("loadAccountSwitchLocalSnapshot")
        val presentation = preload.kotlinFunctionBody("loadAccountSwitchPresentationSeeds")
        val stage = preload.kotlinFunctionBody("stageAccountSwitchLocalSnapshot")
        val rows = body.indexOf("presentedChatList(accountRef, includeArchived = true)")
        val rowsGuard = body.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = rows)
        val presentationStart = body.indexOf("loadAccountSwitchPresentationSeeds", startIndex = rowsGuard)
        val presentationGuard = body.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = presentationStart)
        val snapshot = body.indexOf("AccountSwitchLocalSnapshot(", startIndex = presentationGuard)
        val members = presentation.indexOf("loadAccountSwitchMemberIds")
        val membersGuard = presentation.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = members)
        val directProfiles = presentation.indexOf("val directProfiles", startIndex = membersGuard)
        val directProfilesGuard =
            presentation.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = directProfiles)
        val topBarAwait = presentation.indexOf("topBarProfilesDeferred.await()", startIndex = directProfilesGuard)
        val topBarGuard = presentation.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = topBarAwait)

        assertTrue("setActiveAccount must execute the tested preload plan", "if (plan.loadLocalRows)" in projection)
        assertTrue(
            "setActiveAccount must hand the tested plan itself to the loader",
            "loadAccountSwitchLocalSnapshot(request.label, generation, plan)" in projection,
        )
        assertTrue("the row read must be fenced by the request", rows >= 0 && rowsGuard > rows)
        assertTrue("the presentation read must be fenced by the request", presentationGuard > presentationStart)
        assertTrue(snapshot > presentationGuard)
        assertTrue(membersGuard > members)
        assertTrue(directProfilesGuard > directProfiles)
        assertTrue(topBarGuard > topBarAwait)
        assertTrue("the pre-activation handoff must defer full groups", "groups = emptyList()" in body)
        assertTrue(
            "a missing projection retains unknown target unread state",
            "accountUnreadStore.markUnknown(label)" in stage,
        )
    }

    /** Warm selection reads both profile caches under their shared lock; staging it needs a timed race. */
    @Test
    fun blockingProfileWarmSelectsWorkAtomicallyBeforeLaunchingReads() {
        val body =
            source("state/AppProfilePresentations.kt").readText().kotlinFunctionBody("warmProfilePresentationsBlocking")
        val lock = body.indexOf("synchronized(lock)")
        val selection = body.indexOf("profilePresentationIdsNeedingWarm", startIndex = lock)
        val reads = body.indexOf("coroutineScope", startIndex = selection)

        assertTrue("warm selection must observe both profile caches under their shared lock", lock >= 0)
        assertTrue("profile selection must happen while the shared lock is held", selection > lock)
        assertTrue("profile I/O must start only after the atomic selection", reads > selection)
    }

    /**
     * The batched member read is dropped when the cache generation moved while it or the DM profile warm was in
     * flight. No behavior test invalidates the cache during either suspension.
     */
    @Test
    fun initialMemberProjectionDropsResultsInvalidatedWhileTheBatchReadWasInFlight() {
        val source = chatsControllerSource()
        val body = source.kotlinFunctionBody("seedInitialMemberIdProjection")
        val currentCheck =
            source
                .substringAfter("internal fun ChatsController.initialMemberProjectionIsCurrent(")
                .substringBefore("internal fun ChatsController.initialDirectPeerProfileIds(")
        val loader = source.kotlinFunctionBody("loadInitialMemberIdProjections")
        val capturedEpoch = body.indexOf("expectedCacheEpoch = memberCacheEpoch")
        val ffiRead = body.indexOf("loadInitialMemberIdProjections", startIndex = capturedEpoch)
        val staleCheck = body.indexOf("initialMemberProjectionIsCurrent", startIndex = ffiRead)
        val profileWarm = body.indexOf("warmProfilePresentationsBlocking", startIndex = staleCheck)
        val secondStaleCheck = body.indexOf("initialMemberProjectionIsCurrent", startIndex = profileWarm)
        val publish = body.indexOf("applyInitialMemberIdProjections", startIndex = secondStaleCheck)

        assertTrue("the current cache generation must be captured before suspension", capturedEpoch >= 0)
        assertTrue("the batch FFI read must follow the generation snapshot", ffiRead > capturedEpoch)
        assertTrue("live invalidation must be checked after the FFI read", staleCheck > ffiRead)
        assertTrue("DM local profiles must be awaited before cache publication", profileWarm > staleCheck)
        assertTrue("profile warming must be followed by another generation check", secondStaleCheck > profileWarm)
        assertTrue("stale batch results must be rejected before cache publication", publish > secondStaleCheck)
        assertTrue("the loader must use the batched local projection", "loadGroupMemberIdsPages" in loader)
        assertTrue(
            "the guard must compare the captured account, bind and cache generation",
            "initialMemberFallbackGenerationIsCurrent" in currentCheck &&
                "currentCacheEpoch = memberCacheEpoch" in currentCheck,
        )
    }

    /**
     * Catch-up settles, including the durable push-wake budget, only while its account, runtime and network generation
     * are current, and each recovery entry names its trigger, which decides admission when push storage is
     * unreadable. No behavior test fails when the settlement predicate or either trigger changes.
     */
    @Test
    fun catchUpSettlesForItsCurrentKeyAndEntriesNameTheirTrigger() {
        val recovery = pushWakeRecoverySource().readText()
        val admitted = recovery.kotlinFunctionBody("performAdmittedAccountCatchUp")
        val foreground = recovery.kotlinFunctionBody("catchUpAfterForegroundActivation")
        val drain = recovery.kotlinFunctionBody("drainPendingPushWakeCatchUpIfNeeded")

        assertTrue("isCatchUpKeyCurrent(key)" in admitted.substringBefore("if (claim != null)"))
        assertTrue("settle(nativeSucceeded) { isCatchUpKeyCurrent(key) }" in admitted)
        assertTrue("trigger = PerformanceTrigger.FOREGROUND," in foreground)
        assertTrue("trigger = PerformanceTrigger.PUSH_WAKE," in drain)
    }

    /** Interactive selectors load only authoritative rows before activation. */
    @Test
    fun interactiveSelectorsLoadOnlyAuthoritativeRowsBeforeActivation() {
        val selector = source("ui/account/ProfileSwitcherSelection.kt").readText().kotlinFunctionBody("select")
        val mainShell = source("ui/navigation/MainShell.kt").readText()
        val quickSwitchStart =
            Regex("""fun requestQuickAccountSwitch\(\s*targetAccountRef: String""")
                .find(mainShell)
                ?.range
                ?.first ?: -1
        val quickSwitchEnd = mainShell.indexOf("shellStateHolder.restoreConversationIfReady", quickSwitchStart)
        check(quickSwitchStart >= 0 && quickSwitchEnd > quickSwitchStart) {
            "Missing requestQuickAccountSwitch section"
        }
        val shell = mainShell.substring(quickSwitchStart, quickSwitchEnd)
        val interactive =
            accountSwitchPreloadPlan(
                switchingAccounts = true,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
            )

        assertTrue("interactive account switches must still preload SQLite chat rows", interactive.loadLocalRows)
        assertFalse(
            "interactive account switches must skip member/direct-peer presentation reads before activation",
            interactive.includePresentationSeeds,
        )
        assertTrue(
            "interactive account switches must still seed the top bar's own avatars (#2155)",
            interactive.includeTopBarProfileSeeds,
        )
        assertTrue(
            "the Settings selector must use the interactive local-row boundary",
            "preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS" in selector,
        )
        assertTrue(
            "the chat-list quick selector must use the same interactive local-row boundary",
            "preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS" in shell,
        )
    }

    /** A rejected activation preloads nothing at all, whichever policy asked for it. */
    @Test
    fun rejectedActivationPreloadsNothingForAnyPolicy() {
        AccountSwitchPreloadPolicy.entries.forEach { policy ->
            val inactive = accountSwitchPreloadPlan(true, false, policy)
            assertFalse("a rejected activation must not preload rows for $policy", inactive.loadLocalRows)
            assertFalse(
                "a rejected activation must not preload presentation for $policy",
                inactive.includePresentationSeeds,
            )
            assertFalse(
                "a rejected activation must not preload top-bar profiles for $policy",
                inactive.includeTopBarProfileSeeds,
            )
        }
    }

    /** Every policy's row, presentation and top-bar seed decisions are pinned in one place. */
    @Test
    fun accountSwitchPreloadPlanPinsEveryPolicyBoundary() {
        val sameInteractive =
            accountSwitchPreloadPlan(
                switchingAccounts = false,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS,
            )
        assertFalse(sameInteractive.loadLocalRows)
        assertFalse(sameInteractive.includePresentationSeeds)
        assertFalse(sameInteractive.includeTopBarProfileSeeds)

        val sameFull =
            accountSwitchPreloadPlan(
                switchingAccounts = false,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT,
            )
        assertFalse(sameFull.loadLocalRows)
        assertFalse(sameFull.includePresentationSeeds)
        assertFalse(sameFull.includeTopBarProfileSeeds)

        val conversationFirst =
            accountSwitchPreloadPlan(
                switchingAccounts = true,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST,
            )
        assertFalse(conversationFirst.loadLocalRows)
        assertFalse(conversationFirst.includePresentationSeeds)
        assertFalse(conversationFirst.includeTopBarProfileSeeds)

        val startup =
            accountSwitchPreloadPlan(
                switchingAccounts = false,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
            )
        assertTrue(startup.loadLocalRows)
        assertFalse(startup.includePresentationSeeds)
        assertFalse(
            "startup restoration has no previous account to switch away from",
            startup.includeTopBarProfileSeeds,
        )

        val full =
            accountSwitchPreloadPlan(
                switchingAccounts = true,
                activationStillWanted = true,
                preloadPolicy = AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT,
            )
        assertTrue(full.loadLocalRows)
        assertTrue(full.includePresentationSeeds)
        assertTrue(full.includeTopBarProfileSeeds)
    }

    /** The account sheet dismisses at activation before it reports the switch. */
    @Test
    fun selectorSheetDismissesBeforeReportingTheSwitch() {
        // The shared body parser stops at a default lambda in the signature; inspect the actual selection slot.
        val sheet = accountSelectorSource().readText()
        val selectionSlot = sheet.substringAfter("onSelectProfile = { label ->").substringBefore("onAddProfileOrigin")
        assertTrue(
            "selection must remain owned by the activation callback",
            "selection.select(appState, label) {" in selectionSlot,
        )
        val selectCall = selectionSlot.substringAfter("selection.select(appState, label) {")
        val dismiss = selectCall.indexOf("close()")
        val reset = selectCall.indexOf("switched()")

        assertTrue("the sheet must dismiss at activation before reporting the switch", dismiss >= 0 && reset > dismiss)
    }

    /** AppState forwards the controller's first local frame to the trace owner, which releases startup work. */
    @Test
    fun appStateForwardsTheFirstLocalFrameToTheTrace() {
        assertTrue(
            "AppState must forward the recorder to the performance trace owner",
            "performanceTrace.recordAccountSwitchLocalSnapshotRendered(accountRef, rowCount)" in
                appStateSource().readText(),
        )
    }

    private fun controllersSource(): File = source("state/ChatsController.kt")

    private fun appStateSource(): File = source("state/AppState.kt")

    private fun accountSwitchPreloadSource(): File = source("state/AppStateAccountSwitchPreload.kt")

    private fun pushWakeRecoverySource(): File = source("state/PushWakeRecoveryController.kt")

    private fun accountSelectorSource(): File = source("ui/account/AccountSelectorSheet.kt")

    private fun source(relativePath: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists) ?: error("Missing source file: $relativePath")
}
