package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.legacyUnkeyedConversationShortcutId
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
        val openIndex = directShareBranch.indexOf("openAfterStagedShare(")
        assertTrue("direct shares must prepare without Main-thread provider I/O", stageIndex >= 0)
        assertTrue("direct shares must clear an existing picker", clearIndex >= 0)
        assertTrue("durable local staging must precede acknowledgement", stageIndex < clearIndex)
        val successGuardIndex = directShareBranch.indexOf("if (stagingResult.getOrDefault(false))")
        assertTrue(
            "failed Direct Share staging must remain recoverable",
            successGuardIndex in (stageIndex + 1) until clearIndex,
        )
        assertTrue("the destination opens only after staging and acknowledgement", clearIndex < openIndex)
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
        val nonActiveAccountBranch =
            stagedOpen
                .substringAfter("        } else {", missingDelimiterValue = "")
                .substringBefore("private fun StagedShareOpenEffect(", missingDelimiterValue = "")
        val pendingOpenEffect =
            stagedOpen.substringAfter(
                "    LaunchedEffect(\n        pendingStagedShareOpen,",
                missingDelimiterValue = "",
            )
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
            "stagedShareChatOpener(appState, chatsController, shellStateHolder, openChatForShare)" in source,
        )
        assertTrue(
            "the opener must wire the pending handoff effect to the same holder",
            "StagedShareOpenEffect(appState, chatsController, shellStateHolder, openChatForShare)" in stagedOpen,
        )
        val pendingIndex = nonActiveAccountBranch.indexOf("pendingStagedShareOpen = pending")
        val switchIndex = nonActiveAccountBranch.indexOf("appState.setActiveAccount(accountRef,")
        assertTrue(
            "a superseded share's delayed switch must not activate its account (#3698)",
            "shouldActivate = { pendingStagedShareOpen === pending }" in nonActiveAccountBranch,
        )
        val failedSwitchGuardIndex = nonActiveAccountBranch.indexOf("appState.activeAccountRef != accountRef")
        assertTrue(
            "non-active staging must retain its open before switching accounts",
            pendingIndex >= 0 && pendingIndex < switchIndex,
        )
        assertTrue(
            "a failed switch must discard only its own pending open",
            switchIndex < failedSwitchGuardIndex && "pendingStagedShareOpen === pending" in nonActiveAccountBranch,
        )
        val activeAccountGuardIndex =
            pendingOpenEffect.indexOf("if (appState.activeAccountRef != pending.accountRef) return@LaunchedEffect")
        val openIndex = pendingOpenEffect.indexOf("openChatForShare(allChats, pending.groupIdHex)")
        assertTrue(
            "the staged chat must open only after its account becomes active",
            activeAccountGuardIndex >= 0 && activeAccountGuardIndex < openIndex,
        )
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
        val unkeyed = checkNotNull(legacyUnkeyedConversationShortcutId(accountRef, groupId))
        val keyed = checkNotNull(conversationShortcutId(accountRef, groupId))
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
