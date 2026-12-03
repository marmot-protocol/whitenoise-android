package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.kotlinFunctionBody
import dev.ipf.whitenoise.android.chatsControllerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression coverage for the local-ready account-switch boundary. */
@Suppress("LargeClass") // Source-order assertions share one parser and the same account-switch lifecycle boundary.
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

    /** Local rows, membership and the rendered frame retain their order under one captured bind epoch. */
    @Test
    fun bindPublishesLocalSnapshotsAndAFrameBeforeCatchUp() {
        val body = controllersSource().readText().kotlinFunctionBody("bind")
        val retryLoop = body.indexOf("while (coroutineContext.isActive")
        val catchUpGate = body.indexOf("val catchUpGate = ChatListCatchUpGate()")
        val seededSnapshot = body.indexOf("val seededLocalSnapshot")
        val seededRenderFrame = body.indexOf("awaitRenderedChatListFrame()", startIndex = seededSnapshot)
        val seededCatchUp = body.indexOf("appState.launchCatchUpAccounts()", startIndex = seededRenderFrame)
        val seededRecompute =
            body.indexOf(
                "recompute(scheduleBackgroundEnrichment = false)",
                startIndex = seededCatchUp,
            )
        // Both bounded and complete folder sources consume their initial replacement before returning.
        val firstSnapshot = body.indexOf("liveSubscriptions.openFolderSource(")
        val localRowsReady = body.indexOf("recordAccountSwitchLocalRowsReady", startIndex = firstSnapshot)
        val secondSnapshot = body.indexOf("chatStream.snapshot()")
        val memberProjection = body.indexOf("seedInitialMemberIdProjection(accountRef, epoch)")
        val publishReady = body.indexOf("isLoading = false", startIndex = secondSnapshot)
        val renderFrame = body.indexOf("awaitRenderedChatListFrame()", startIndex = publishReady)
        val catchUp = body.indexOf("connectionOwner.launchCatchUp()", startIndex = renderFrame)
        val initialValidation = body.indexOf("connectionOwner.beginSubscriptionValidation")
        val retryAttempt = body.indexOf("connectionOwner.beginSessionAttempt", startIndex = initialValidation)

        assertTrue("a constructor seed must be detected before bind clears state", seededSnapshot >= 0)
        assertTrue(
            "the catch-up gate must be scoped to the bind rather than a retry iteration",
            catchUpGate in 0..<retryLoop,
        )
        assertTrue("the seeded target list must draw before its catch-up starts", seededCatchUp > seededRenderFrame)
        assertTrue(
            "deferred rosters must wait for the batched live hydration instead of starting an N-call fan-out",
            seededRecompute > seededCatchUp,
        )
        assertTrue("chat-list snapshot must be read", firstSnapshot >= 0)
        assertTrue("cached-row timing must follow its local snapshot", localRowsReady > firstSnapshot)
        assertTrue("chats snapshot must follow the chat-list snapshot", secondSnapshot > firstSnapshot)
        assertCapturedBindEpochFences(body, firstSnapshot, secondSnapshot, memberProjection)
        assertTrue("the local member projection must follow both row snapshots", memberProjection > secondSnapshot)
        assertTrue("member-derived UI must be ready before the first visible frame", publishReady > memberProjection)
        assertTrue("the local snapshot must get a rendered frame before catch-up", renderFrame > publishReady)
        assertTrue("relay catch-up must start only after the rendered local frame", catchUp > renderFrame)
        assertTrue(
            "a retry must be able to re-prove application readiness",
            body.indexOf("pendingReadinessCatchUp", startIndex = catchUp) > catchUp,
        )
        assertEquals(
            "local subscription reopening must not launch another full catch-up",
            1,
            Regex("connectionOwner\\.launchCatchUp\\(\\)").findAll(body).count(),
        )
        assertTrue(
            "live consumers must start after catch-up is launched",
            body.indexOf("runUntilFirstLiveSubscriptionEnds(") > catchUp,
        )
        assertTrue("the first UI projection bind must validate without presenting a retry", initialValidation >= 0)
        assertTrue("only a later subscription iteration may present Connecting", retryAttempt > initialValidation)
    }

    /** A single captured epoch guards both native snapshots before membership publication. */
    private fun assertCapturedBindEpochFences(
        body: String,
        firstSnapshot: Int,
        secondSnapshot: Int,
        memberProjection: Int,
    ) {
        val capturedEpoch = body.indexOf("val epoch = bindEpoch")
        val groupSnapshotFence = body.indexOf("if (!isActiveBindEpoch(epoch)) break", startIndex = secondSnapshot)
        assertTrue("the bind epoch must be captured before the first native read", capturedEpoch in 0..<firstSnapshot)
        assertTrue(
            "a late group snapshot must be fenced before membership hydration",
            groupSnapshotFence in (secondSnapshot + 1)..<memberProjection,
        )
    }

    /** The facade still delegates native preloads and atomically publishes the prepared one-shot projection. */
    @Test
    fun targetLocalSnapshotIsLoadedAndGenerationFencedBeforeAccountPublication() {
        val source = appStateSource().readText()
        val restore = source.kotlinFunctionBody("prepare")
        val projection = accountSwitchPreloadSource().readText().kotlinFunctionBody("projectActivation")
        assertTrue(
            "the activation facade forwards its generation unchanged",
            "projectActivation(request, generation, switchingAccounts, restored)" in
                source
                    .substringAfter("override suspend fun loadLocalProjection(")
                    .substringBefore("override fun canPublish("),
        )
        val publish = source.kotlinFunctionBody("publish")
        assertTrue(
            "native projection reads retain their request token",
            "loadAccountSwitchLocalSnapshot(request.label, generation, plan)" in projection,
        )
        assertFalse(
            "native restoration inside the lifetime gate must not hold it across the local projection read",
            "loadAccountSwitchLocalSnapshot" in restore,
        )
        val cacheClear = publish.indexOf("clearCrossAccountCaches()")
        val stage = publish.indexOf("stageAccountSwitchLocalSnapshot(")
        val profiles = publish.indexOf("currentStartupProfiles.forEach(::applyAccountSwitchProfileSeed)")
        val active = publish.indexOf("activeAccountRef = label")
        assertTrue("cache clearing precedes prepared projection staging", cacheClear >= 0 && stage > cacheClear)
        assertTrue("self metadata precedes active-label publication", profiles > stage && active > profiles)
        val stageBody = accountSwitchPreloadSource().readText().kotlinFunctionBody("stageAccountSwitchLocalSnapshot")
        val unread = stageBody.indexOf("accountUnreadValueFromRows")
        val handoff = stageBody.indexOf("accountSwitchHandoff.publish(requestGeneration, localSnapshot)")
        assertTrue("target unread state precedes the one-shot handoff", unread >= 0 && handoff > unread)
        assertTrue(
            "a missing projection retains unknown target unread state",
            "accountUnreadStore.markUnknown(label)" in stageBody,
        )
    }

    @Test
    fun localPreloadFencesEverySuspendingStageAndDefersLiveSubscriptions() {
        val source = accountSwitchPreloadSource().readText()
        val body = source.kotlinFunctionBody("loadAccountSwitchLocalSnapshot")
        val presentation = source.kotlinFunctionBody("loadAccountSwitchPresentationSeeds")
        val rows = body.indexOf("presentedChatList(accountRef, includeArchived = true)")
        val rowsGuard = body.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = rows)
        val rowsReady = body.indexOf("\"cached-chat-rows-ready\"", startIndex = rowsGuard)
        val presentationStart = body.indexOf("loadAccountSwitchPresentationSeeds", startIndex = rowsReady)
        val presentationGuard = body.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = presentationStart)
        val snapshot = body.indexOf("AccountSwitchLocalSnapshot(", startIndex = presentationGuard)
        val topBarProfiles = presentation.indexOf("topBarProfilesDeferred = async")
        val members = presentation.indexOf("loadAccountSwitchMemberIds")
        val membersGuard = presentation.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = members)
        val directProfiles = presentation.indexOf("val directProfiles", startIndex = membersGuard)
        val directProfilesGuard =
            presentation.indexOf(
                "ensureAccountSwitchRequestIsCurrent",
                startIndex = directProfiles,
            )
        val topBarAwait = presentation.indexOf("topBarProfilesDeferred.await()", startIndex = directProfilesGuard)
        val topBarGuard = presentation.indexOf("ensureAccountSwitchRequestIsCurrent", startIndex = topBarAwait)

        assertTrue("one authoritative presented-row read must replace temporary subscription admission", rows >= 0)
        assertTrue(rowsGuard > rows)
        assertTrue("row readiness must be recorded after the generation guard", rowsReady > rowsGuard)
        assertTrue("identity presentation must follow the authoritative rows", presentationStart > rowsReady)
        assertTrue(presentationGuard > presentationStart)
        assertTrue(snapshot > presentationGuard)
        assertTrue(
            "the handoff must retain MDK's selected presentations for the first frame",
            "presentedRows = presentedRows" in body,
        )
        assertTrue("the pre-activation handoff must defer full groups", "groups = emptyList()" in body)
        assertFalse("chat-list live admission belongs to the target controller", "openPresentedChatList" in body)
        assertFalse("full group projection belongs to the target controller", "subscribeChats" in body)
        assertTrue("bounded top-bar profiles must overlap member projection", topBarProfiles in 0..<members)
        assertTrue(membersGuard > members)
        assertTrue(directProfilesGuard > directProfiles)
        assertTrue(topBarGuard > topBarAwait)
    }

    @Test
    fun localProfileWarmUsesTheTargetAccountAndSharedTopBarLimit() {
        val snapshot = accountSwitchPreloadSource().readText().kotlinFunctionBody("loadAccountSwitchPresentationSeeds")
        val directPeers =
            accountSwitchSnapshotSource()
                .readText()
                .kotlinFunctionBody("accountSwitchDirectPeerProfileIds")

        assertTrue(
            "the target ref must own the bounded top-bar profile seed projection",
            "accountSwitchProfileSeedIds(emptyList(), accounts, accountRef)" in snapshot,
        )
        assertTrue(
            "direct peers must still derive from the identity-critical member projection",
            "initialDirectPeerProfileIds" in directPeers,
        )
        assertTrue(
            "top-bar and direct-peer seeds must be merged before publication",
            "directProfiles + topBarProfiles" in snapshot,
        )
        val seedProjection =
            source("state/AccountSwitcherPresentation.kt")
                .readText()
                .substringAfter("internal fun accountSwitchProfileSeedIds(")
                .substringBefore("/**")
        assertTrue(
            "the shared top-bar limit must bound profile warming",
            "take(MAX_TOP_BAR_OTHER_ACCOUNTS)" in seedProjection,
        )
    }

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

    @Test
    fun initialMemberProjectionDropsResultsInvalidatedWhileTheBatchReadWasInFlight() {
        val source = chatsControllerSource()
        val body = source.kotlinFunctionBody("seedInitialMemberIdProjection")
        val currentCheck =
            source
                .substringAfter("internal fun ChatsController.initialMemberProjectionIsCurrent(")
                .substringBefore("internal fun ChatsController.initialDirectPeerProfileIds(")
        val loader = source.kotlinFunctionBody("loadInitialMemberIdProjections")
        val publisher = source.kotlinFunctionBody("applyInitialMemberIdProjections")
        val capturedEpoch = body.indexOf("expectedCacheEpoch = memberCacheEpoch")
        val ffiRead = body.indexOf("loadInitialMemberIdProjections", startIndex = capturedEpoch)
        val staleCheck = body.indexOf("initialMemberProjectionIsCurrent", startIndex = ffiRead)
        val profileWarm = body.indexOf("warmProfilePresentationsBlocking", startIndex = staleCheck)
        val secondStaleCheck = body.indexOf("initialMemberProjectionIsCurrent", startIndex = profileWarm)
        val publish = body.indexOf("applyInitialMemberIdProjections", startIndex = secondStaleCheck)
        val guardCapturesGeneration =
            "initialMemberFallbackGenerationIsCurrent" in currentCheck &&
                "currentCacheEpoch = memberCacheEpoch" in currentCheck
        val publisherReplacesCache = "memberCacheByGroup = updatedCache" in publisher

        assertTrue("the current cache generation must be captured before suspension", capturedEpoch >= 0)
        assertTrue("the batch FFI read must follow the generation snapshot", ffiRead > capturedEpoch)
        assertTrue("live invalidation must be checked after the FFI read", staleCheck > ffiRead)
        assertTrue("DM local profiles must be awaited before cache publication", profileWarm > staleCheck)
        assertTrue("profile warming must be followed by another generation check", secondStaleCheck > profileWarm)
        assertTrue("stale batch results must be rejected before cache publication", publish > secondStaleCheck)
        assertTrue("the loader must use the batched local projection", "loadGroupMemberIdsPages" in loader)
        assertTrue("the guard must compare the captured cache generation", guardCapturesGeneration)
        assertTrue("the publisher must replace the cache only after validation", publisherReplacesCache)
    }

    /** Member-derived readiness is emitted only after the captured epoch's local membership has loaded. */
    @Test
    fun memberDerivedReadinessIsRecordedBeforeTheFirstVisibleFrame() {
        val body = controllersSource().readText().kotlinFunctionBody("bind")
        val seed = body.indexOf("seedInitialMemberIdProjection(accountRef, epoch)")
        val readiness = body.indexOf("recordMemberDerivedLocalReadyIfComplete()", startIndex = seed)
        val publishReady = body.indexOf("isLoading = false", startIndex = readiness)

        assertTrue("local membership must be seeded", seed >= 0)
        assertTrue("member-derived readiness must be checked after seeding", readiness > seed)
        assertTrue("member-derived readiness must precede visible publication", publishReady > readiness)
    }

    /** Keeps process-scoped catch-up fenced by account, runtime, and shared network lifetime. */
    @Test
    fun catchUpLaunchIsProcessScopedAndDeduplicated() {
        val body = pushWakeRecoverySource().readText().kotlinFunctionBody("launchAccountCatchUp")
        val admitted = pushWakeRecoverySource().readText().kotlinFunctionBody("performAdmittedAccountCatchUp")
        val instrumented = pushWakeRecoverySource().readText().kotlinFunctionBody("instrumentedCatchUpAccounts")
        val coordinator = connectivityRuntimeSource().readText()

        assertTrue(
            "a blocked catch-up must run outside the controller bind job",
            "accountCatchUpCoordinator.launch" in body,
        )
        assertTrue(
            "readiness callers must receive a result without owning the native job",
            "val result: CompletableDeferred<AccountCatchUpResult>" in coordinator,
        )
        assertTrue(
            "only identity-matched callers may share an active catch-up",
            "request.key == key" in coordinator,
        )
        assertTrue(
            "the background job must run the result-bearing best-effort catch-up",
            "instrumentedCatchUpAccounts(trigger)" in admitted &&
                "catchUpAccountsBestEffort()" in instrumented,
        )
        assertTrue(
            "completion must be fenced by account, runtime, and network generation",
            "performAccountCatchUp(key, trigger)" in body &&
                "isCatchUpKeyCurrent(key)" in admitted,
        )
    }

    /** Foreground recovery shares catch-up without issuing a second transport wake. */
    @Test
    fun foregroundRecoveryUsesTheSharedCatchUpOnly() {
        val body = pushWakeRecoverySource().readText().kotlinFunctionBody("catchUpAfterForegroundActivation")

        assertFalse("foreground recovery must not duplicate the transport wake", "notifyConnectivityRestored()" in body)
        assertTrue(
            "foreground recovery must use the post-trigger catch-up boundary",
            Regex(
                """catchUpAfterObservedPushWake\(\s*""" +
                    """pendingGeneration\s*=\s*pendingGeneration,\s*""" +
                    """trigger\s*=\s*PerformanceTrigger\.FOREGROUND,\s*\)""",
            ).containsMatchIn(body),
        )
    }

    /** Durable push recovery joins the same process-owned native call. */
    @Test
    fun pushWakeRecoveryUsesTheSharedCatchUp() {
        val body = pushWakeRecoverySource().readText().kotlinFunctionBody("drainPendingPushWakeCatchUpIfNeeded")

        assertTrue(
            "push-wake recovery must use the post-trigger catch-up boundary",
            Regex(
                """catchUpAfterObservedPushWake\(\s*""" +
                    """pendingGeneration\s*=\s*pendingGeneration,\s*""" +
                    """trigger\s*=\s*PerformanceTrigger\.PUSH_WAKE,\s*\)""",
            ).containsMatchIn(body),
        )
        assertFalse("push-wake recovery must not bypass coordination", "catchUpAccountsBestEffort()" in body)
    }

    /** Interactive selectors load only authoritative rows before activation. */
    @Test
    fun interactiveSelectorsLoadOnlyAuthoritativeRowsBeforeActivation() {
        val projection = accountSwitchPreloadSource().readText().kotlinFunctionBody("projectActivation")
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
            "setActiveAccount must execute the tested preload plan",
            "if (plan.loadLocalRows)" in projection,
        )
        assertTrue(
            "setActiveAccount must hand the tested plan itself to the loader",
            "loadAccountSwitchLocalSnapshot(request.label, generation, plan)" in projection,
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

    /** Selector dismisses at activation boundary instead of awaiting post switch work. */
    @Test
    fun selectorDismissesAtActivationBoundaryInsteadOfAwaitingPostSwitchWork() {
        val selection = source("ui/account/ProfileSwitcherSelection.kt").readText().kotlinFunctionBody("select")
        // The shared body parser stops at a default lambda in the signature; inspect the actual selection slot.
        val sheet = accountSelectorSource().readText()

        val switchCall = selection.substringAfter("appState.setActiveAccount(")
        val activation = switchCall.indexOf("onActivated = {")
        val completion = switchCall.indexOf("onActivated()", startIndex = maxOf(activation, 0))
        val selectionSlot = sheet.substringAfter("onSelectProfile = { label ->").substringBefore("onAddProfileOrigin")
        assertTrue(
            "selection must remain owned by the activation callback",
            "selection.select(appState, label) {" in selectionSlot,
        )
        val selectCall = selectionSlot.substringAfter("selection.select(appState, label) {")
        val dismiss = selectCall.indexOf("close()")
        val reset = selectCall.indexOf("switched()")

        assertTrue(
            "the selection owner must complete inside setActiveAccount's activation boundary",
            activation >= 0 && completion > activation,
        )
        assertTrue(
            "the sheet must dismiss at activation before reporting the switch",
            dismiss >= 0 && reset > dismiss,
        )
    }

    @Test
    fun firstLocalFrameTimingTraceIsTargetScopedAndPrivacySafe() {
        val traceSource = performanceTraceSource().readText()
        val recorder = traceSource.kotlinFunctionBody("recordAccountSwitchLocalSnapshotRendered")
        val bind = controllersSource().readText().kotlinFunctionBody("bind")

        assertTrue(
            "trace must reject a stale controller from another account",
            "trace.accountRef != accountRef" in recorder,
        )
        assertTrue(
            "trace must reject a controller that is no longer active",
            "activeAccountRef != accountRef" in recorder,
        )
        assertTrue(
            "a stale controller must be rejected before publishing startup readiness",
            recorder.indexOf("activeAccountRef != accountRef") <
                recorder.indexOf("recordStartupLocalSnapshotRendered()"),
        )
        assertTrue(
            "trace must use a monotonic elapsed clock",
            "SystemClock.elapsedRealtime() - trace.startedAtMs" in recorder,
        )
        assertTrue("trace must report only timing and a small row count", "rows=\$rowCount" in recorder)
        assertFalse(
            "trace output must not include an account identifier",
            "trace.accountRef" in recorder.substringAfter("appStateDebug"),
        )
        assertTrue(
            "AppState must forward the recorder to the performance trace owner",
            "performanceTrace.recordAccountSwitchLocalSnapshotRendered(accountRef, rowCount)" in
                appStateSource().readText(),
        )
        assertTrue(
            "the trace must be recorded only after the local frame boundary",
            bind.indexOf("recordAccountSwitchLocalSnapshotRendered") >
                bind.indexOf("awaitRenderedChatListFrame()"),
        )
    }

    @Test
    fun readinessStageTracesAreTargetScopedAndPrivacySafe() {
        val source = performanceTraceSource().readText()
        val localRows = source.kotlinFunctionBody("recordAccountSwitchLocalRowsReady")
        val memberDerived = source.kotlinFunctionBody("recordAccountSwitchMemberDerivedLocalReady")
        val stageRecorder = source.kotlinFunctionBody("recordPendingAccountSwitchStage")

        listOf(localRows, memberDerived).forEach { recorder ->
            assertTrue("stale account stages must be rejected", "activeAccountRef != accountRef" in recorder)
        }
        assertTrue(
            "switch stages must reject a superseded trace",
            "trace.accountRef != accountRef" in stageRecorder,
        )
        assertTrue(
            "stage records must use the monotonic startup clock",
            "SystemClock.elapsedRealtime()" in stageRecorder,
        )
        assertTrue(
            "stage output may contain only stage, elapsed time, and row count",
            "rows=\$rowCount" in stageRecorder,
        )
        assertFalse("stage output must not interpolate an account identifier", "accountRef}" in stageRecorder)
    }

    private fun controllersSource(): File = source("state/ChatsController.kt")

    private fun appStateSource(): File = source("state/AppState.kt")

    private fun performanceTraceSource(): File = source("state/AppPerformanceTrace.kt")

    private fun accountSwitchPreloadSource(): File = source("state/AppStateAccountSwitchPreload.kt")

    private fun pushWakeRecoverySource(): File = source("state/PushWakeRecoveryController.kt")

    private fun accountSwitchSnapshotSource(): File = source("state/AccountSwitchLocalSnapshot.kt")

    private fun connectivityRuntimeSource(): File = source("state/ChatListConnectivityRuntime.kt")

    private fun accountSelectorSource(): File = source("ui/account/AccountSelectorSheet.kt")

    private fun source(relativePath: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists) ?: error("Missing source file: $relativePath")
}
