package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.resolveShareDirectGroupId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MainShellShareRoutingCoverageTest {
    /** Persistence must precede every phase/account/readiness gate and ordinary shares promote immediately. */
    @Test fun inboundRequestIsDurableBeforeReadinessAndOrdinaryPickerPromotion() {
        val source = mainShellSource().readText()
        val routing =
            source
                .substringAfter("val request =\n            preparedShareRequest", missingDelimiterValue = "")
                .substringBefore("\n    // Upgrade a provisional open", missingDelimiterValue = "")
        val presentationGateIndex = routing.indexOf("shouldPresentInboundShare(")
        val ordinaryBranchIndex = routing.indexOf("request.shortcutId.isNullOrBlank()")
        val chatReadinessIndex = routing.indexOf("val chatListReady =")
        assertTrue(
            "routing must require imported private content",
            "inboundShareRequest?.takeIf { it.payload.importReady }" in source,
        )
        val importer =
            mainShellSource()
                .parentFile.parentFile.parentFile
                .resolve("share/InboundShareImport.kt")
                .readText()
        val saveIndex = importer.indexOf("store.save(request)")
        val readyIndex = importer.indexOf("holder.acceptInboundShareRequest(ready")
        assertTrue(
            "private intake must finish before the shell receives a ready request",
            saveIndex >= 0 && readyIndex > saveIndex,
        )
        assertTrue(presentationGateIndex >= 0)
        assertTrue(presentationGateIndex < ordinaryBranchIndex)
        assertTrue("ordinary shares must not wait for chat-list readiness", ordinaryBranchIndex < chatReadinessIndex)
    }

    /** Direct shortcut routing prepares off-main, clears ownership once, then opens. */
    @Test fun directShareStagesOffMainThenClearsBeforeOpening() {
        val directShareBranch =
            mainShellSource()
                .readText()
                .substringAfter("if (directGroupId != null) {", missingDelimiterValue = "")
                .substringBefore("} else if (ownsShare(request.requestId)) {", missingDelimiterValue = "")
        val stageIndex = directShareBranch.indexOf("stageInboundShareForFirstFrame(")
        val clearIndex = directShareBranch.indexOf("clearSharePickerRequest()")
        val targetIndex = directShareBranch.indexOf("val target = chatsController.retainedShareTarget(directGroupId)")
        val openIndex = directShareBranch.indexOf("finishStagedShareOpen(target, 0, openChatForShare)")
        assertTrue("direct shares must prepare without Main-thread provider I/O", stageIndex >= 0)
        assertTrue("direct shares must clear an existing picker", clearIndex >= 0)
        assertTrue("durable local staging must precede acknowledgement", stageIndex < clearIndex)
        val successGuardIndex = directShareBranch.indexOf("if (stagingResult.getOrDefault(false))")
        assertTrue(
            "failed Direct Share staging must remain recoverable",
            successGuardIndex in (stageIndex + 1) until clearIndex,
        )
        assertTrue("a shortcut can open only a retained target", targetIndex in (clearIndex + 1) until openIndex)
        assertTrue(
            "direct routing must not acknowledge the same request a second time",
            "onShareRequestHandled(request)" !in directShareBranch,
        )
    }

    /** The shared cleanup callback owns the single acknowledgement for raw intents. */
    @Test fun pickerCleanupAcknowledgesOnlyTheMatchingUnpromotedRequest() {
        val source = mainShellSource().readText()
        val cleanup =
            source
                .substringAfter("val clearSharePickerRequest: () -> Unit = {", missingDelimiterValue = "")
                .substringBefore("    val stageShareToChats:", missingDelimiterValue = "")
        val clearIndex = cleanup.indexOf("shellStateHolder.clearPendingShareRequest(requestId)")
        val matchIndex = cleanup.indexOf("inboundShareRequest?.requestId == request.requestId")
        val acknowledgeIndex = cleanup.indexOf("onShareRequestHandled(request)")
        assertTrue(clearIndex >= 0)
        assertTrue(matchIndex > clearIndex)
        assertTrue(acknowledgeIndex > matchIndex)
    }

    /** The picker account owns the draft and the subsequent chat open. */
    @Test fun pickerAccountFlowsExplicitlyIntoStagingAndCrossAccountNavigation() {
        val shell = mainShellSource()
        val source = shell.readText()
        val pickerCallback =
            source
                .substringAfter("onStage = { accountRef, groupIds ->", missingDelimiterValue = "")
                .substringBefore("                },", missingDelimiterValue = "")
        val shareStageSection =
            source
                .substringAfter("val stageShareToChats:", missingDelimiterValue = "")
                .substringBefore("    ConversationShortcutRefreshEffect(", missingDelimiterValue = "")
        val stagedOpen = shell.parentFile.resolve("StagedShareChatOpen.kt").readText()
        val opener = stagedOpen.substringAfter("fun MainShellStateHolder.openAfterStagedShare(", "")
        val pendingOpenEffect =
            stagedOpen.substringAfter("internal fun StagedShareOpenEffect(", missingDelimiterValue = "")
        assertTrue(
            "picker callback must forward its chosen account",
            "stageShareToChats(request, accountRef, groupIds)" in pickerCallback,
        )
        assertTrue(
            "staging must not fall back to the globally active account",
            "appState.stageInboundShareForFirstFrame(accountRef, groupIds, request.payload)" in shareStageSection,
        )
        assertTrue(
            "the shell must use the staged-share opener with the retained holder",
            "shellStateHolder.openAfterStagedShare(appState, request.requestId, accountRef, groupIds)" in
                shareStageSection,
        )
        assertTrue(
            "the shell must wire the pending handoff effect to the same holder",
            "StagedShareOpenEffect(appState, chatsController, shellStateHolder, openChatForShare)" in source,
        )
        val pendingIndex = opener.indexOf("pendingStagedShareOpen = pending")
        val switchIndex = opener.indexOf("appState.setActiveAccount(")
        assertTrue(
            "a superseded share's delayed switch must not activate its account (#3698)",
            "shouldActivate = { pendingStagedShareOpen === pending && pending.isCurrentFor(appState) }" in opener,
        )
        val failedSwitchGuardIndex = opener.indexOf("appState.activeAccountRef != accountRef")
        assertTrue(
            "non-active staging must retain its open before switching accounts",
            pendingIndex >= 0 && pendingIndex < switchIndex,
        )
        assertTrue(
            "a failed switch must discard only its own pending open",
            switchIndex < failedSwitchGuardIndex && "pendingStagedShareOpen === pending" in opener,
        )
        val activeAccountGuardIndex =
            pendingOpenEffect.indexOf("if (appState.activeAccountRef != pending.accountRef) return@LaunchedEffect")
        val openIndex = pendingOpenEffect.indexOf("openChatForShare(item)")
        assertTrue(
            "the staged chat must open only after its account becomes active",
            activeAccountGuardIndex >= 0 && activeAccountGuardIndex < openIndex,
        )
    }

    /** Only explicit picker selections may resolve a missing chat through the exact MDK read. */
    @Test fun bothPickerPathsFinishThroughOneEligibleTargetLookup() {
        val shell = mainShellSource()
        val source = shell.readText()
        val staged = shell.parentFile.resolve("StagedShareChatOpen.kt").readText()
        val resetIndex = source.indexOf("shellNav(ShellNavEvent.AccountSwitched(")
        val effectIndex = source.indexOf("StagedShareOpenEffect(")
        assertTrue("the account reset cannot clear a preloaded destination", resetIndex in 0 until effectIndex)
        val opener =
            staged
                .substringAfter("internal fun MainShellStateHolder.openAfterStagedShare(")
                .substringBefore("internal fun WhiteNoiseAppState.presentExplicitShareRejection")
        val effect = staged.substringAfter("internal fun StagedShareOpenEffect(", missingDelimiterValue = "")
        val pendingIndex = opener.indexOf("pendingStagedShareOpen = pending")
        val switchIndex = opener.indexOf("if (accountRef != appState.activeAccountRef)")
        assertTrue("both paths hand off the first destination", "groupIdHex = groupIds.first()" in opener)
        assertTrue(pendingIndex in 0 until switchIndex)
        val readIndex = effect.indexOf("chatsController.stagedShareTarget(pending.groupIdHex)")
        val ownershipIndex = effect.lastIndexOf("if (pendingStagedShareOpen !== pending)")
        val awaitIndex = effect.indexOf("lookup.await()")
        val eligibilityIndex = effect.indexOf("target?.eligibleRow()")
        val finishIndex = effect.indexOf("appState.finishStagedShareOpen(item,")
        assertTrue(
            "membership must be rechecked after the lookup resumes and before navigation",
            awaitIndex >= 0 &&
                awaitIndex < ownershipIndex &&
                ownershipIndex < eligibilityIndex &&
                eligibilityIndex < finishIndex,
        )
        val openIndex = effect.indexOf("openChatForShare(item)")
        assertTrue(
            "only the current request may navigate",
            readIndex >= 0 && readIndex < ownershipIndex && ownershipIndex < openIndex,
        )
        assertTrue("resolveChatListActionRow(groupIdHex, owner)" in staged)
        assertTrue("isEligibleForwardTarget(item," in staged)
        assertTrue("staging must never be retried by navigation", "stageInboundShare" !in staged)
    }

    @Test fun signInReviewRetiresThePickerAndAnyDeferredShareOpenBeforeRoutingToDevices() {
        val source = mainShellSource().readText()
        assertTrue(
            "share staging must check the live owner before recomposition can update its inputs",
            "shellStateHolder.visibleShareRequest?.requestId == id" in source,
        )
        assertTrue("shouldCommit = { ownsShare(request.requestId) }" in source)
        assertTrue("                        ownsShare(request.requestId)" in source)
        val routeStart = "SignInDevicesRouteEffect(appState, previousActiveAccountRef) {"
        val openAccount = "shellNav(ShellNavEvent.OpenSettings(SettingsDetail.Account))"
        val route =
            source
                .substringAfter(routeStart, missingDelimiterValue = "")
                .substringBefore(openAccount, missingDelimiterValue = "")
        val settingsIndex = route.length
        assertTrue(route.indexOf("clearSharePickerRequest()") in 0 until settingsIndex)
        assertTrue(route.indexOf("pendingStagedShareOpen = null") in 0 until settingsIndex)
    }

    /** The invite chooser reads the live route, so a Settings open just before staging ends wins. */
    @Test fun invitePromptChecksTheLiveSectionBeforeLaunchingTheChooser() {
        val chatsActive =
            mainShellSource()
                .readText()
                .substringAfter("val chatsActive = {", missingDelimiterValue = "")
                .substringBefore("\n    }", missingDelimiterValue = "")
        assertTrue(
            "chatsActive must read the navigator's section, not a value captured by the last composition",
            "appState.canShareFromChats(shellStateHolder.sectionState.sectionName," in chatsActive,
        )
        assertTrue(
            "ChatsScreen must receive the live guard",
            "chatsActive = chatsActive," in mainShellSource().readText(),
        )
    }

    /** External ACTION_SEND intents with unkeyed SHA-256 shortcut IDs cannot bypass the Share Chat Picker (#5135). */
    @Test fun directShareRejectsUnkeyedDeterministicShortcutIds() {
        val accountRef = "account-a"
        val groupId = "group-target"
        val unkeyed = checkNotNull(conversationShortcutId(accountRef, groupId))
        val keyed = checkNotNull(directShareConversationShortcutId(accountRef, groupId))
        assertNotEquals(unkeyed, keyed)

        val payload =
            SharePayload(text = "forged direct share", streamUris = emptyList(), intentMimeType = "text/plain")
        assertNull(
            "unkeyed deterministic SHA-256 shortcut ID must not route directly into a conversation",
            resolveShareDirectGroupId(ShareRequest(payload, shortcutId = unkeyed), accountRef, setOf(groupId)),
        )
        assertEquals(
            groupId,
            resolveShareDirectGroupId(ShareRequest(payload, shortcutId = keyed), accountRef, setOf(groupId)),
        )
    }

    private fun mainShellSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing MainShell.kt source file")
}
