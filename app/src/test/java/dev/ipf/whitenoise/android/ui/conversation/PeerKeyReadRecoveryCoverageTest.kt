package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.bracedBlockAfter
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner.appProductionKotlinFiles
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner.countPeerPqKeyAlertsReferences
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner.stripCommentsAndStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards peer-key read coalescing, TOCTOU readiness, transient retries, status copy, and invite IME insets (#5900). */
class PeerKeyReadRecoveryCoverageTest {
    /** Pins exact `peerPqKeyAlerts` reference counts across every non-test flavor source set to the two funnels. */
    @Test fun peerPqKeyAlertsCallsArePinnedAcrossAllProductionSourceSets() {
        val sources =
            appProductionKotlinFiles().associate { file ->
                file.invariantSeparatorsPath.substringAfter("app/") to file.readText()
            }
        verifyPeerPqKeyAlertsCallCounts(sources)
    }

    /** Both observers funnel reads through coalesced startup-aware retries with post-suspend TOCTOU protection. */
    @Test fun peerKeyObserversAndRetryHelperEnforceCoalescingAndToctouGuards() {
        val inviteSource = appModuleSource(INVITE_KEY_CHECK_PATH)
        val warningSource = appModuleSource(PEER_KEY_WARNING_PATH)
        val retrySource = appModuleSource(PEER_KEY_RETRY_PATH)
        verifyInviteKeyCheckObserver(inviteSource.functionBody("rememberInviteKeyCheck"))
        verifyPeerKeyObserver(
            warningSource.functionBody("PeerKeyObserver"),
            warningSource.functionBody("loadPeerKeyPresentation"),
            warningSource.functionBody("PeerKeyWarningCard"),
        )
        verifyRetryFunnel(
            retryBody = retrySource.functionBody("readPeerKeysWithRetry"),
            attemptBody = retrySource.functionBody("runPeerKeyAttempt"),
            readyBody = retrySource.functionBody("peerKeyRuntimeReady"),
            alertsBody = retrySource.functionBody("readPeerKeyAlerts"),
        )
    }

    /** UI surfaces explain checking/failure states per branch, require explicit invite args, and honor IME/topBar. */
    @Test fun inviteAndPeerKeySurfacesEnforceCopyExplicitArgsScrollTopBarAndIme() {
        val inviteSource = appModuleSource(INVITE_KEY_CHECK_PATH)
        val previewSource = appModuleSource(INVITE_PREVIEW_PATH)
        val warningSource = appModuleSource(PEER_KEY_WARNING_PATH)
        val scaffoldSource = appModuleSource(FOCUSED_SCAFFOLD_PATH)
        verifyInviteKeyExplanation(inviteSource.functionBody("InviteKeyExplanation"))
        verifyPeerKeyReadFailureCallout(warningSource.functionBody("PeerKeyReadFailureCallout"))
        verifyInvitationActionsContract(previewSource, scaffoldSource)
    }

    /** Adversarial probes confirm observer, template/ref/backtick call-site, and TOCTOU gates fail closed. */
    @Test fun observerCallSiteAndToctouNegativeProbesFailClosed() {
        val inviteSource = appModuleSource(INVITE_KEY_CHECK_PATH)
        val retrySource = appModuleSource(PEER_KEY_RETRY_PATH)
        val baseSources =
            mapOf(
                PEER_KEY_RETRY_PATH to retrySource,
                PEER_KEY_CHANGES_PATH to appModuleSource(PEER_KEY_CHANGES_PATH),
            )

        assertFailsWithMessage("readPeerKeyAlerts") {
            val commented =
                inviteSource
                    .functionBody("rememberInviteKeyCheck")
                    .replace(
                        "appState.readPeerKeyAlerts(owner, revision)",
                        "// appState.readPeerKeyAlerts(owner, revision)",
                    )
            verifyInviteKeyCheckObserver(commented)
        }
        val extraCallers =
            listOf(
                "suspend fun f() = marmotIo { \"\${peerPqKeyAlerts(\"a\")}\" }",
                "val ref = MarmotInterface::peerPqKeyAlerts",
                "suspend fun f() = marmotIo { `peerPqKeyAlerts`(\"a\") }",
            )
        extraCallers.forEach { snippet ->
            assertFailsWithMessage("peerPqKeyAlerts") {
                verifyPeerPqKeyAlertsCallCounts(baseSources + ("src/play/java/ExtraCaller.kt" to snippet))
            }
        }
        assertEquals(
            "Longer identifier prefixes must not trigger false positives",
            0,
            countPeerPqKeyAlertsReferences("fun log() { log_peerPqKeyAlerts(\"a\") }"),
        )
        assertFailsWithMessage("BEFORE result.isSuccess") {
            val rewritten =
                retrySource
                    .functionBody("runPeerKeyAttempt")
                    .replace("return when {", "val settled = when {")
                    .replace("!runtimeReady() -> PeerKeyReadResult.Unavailable\n", "")
            verifyRetryFunnel(
                retryBody = retrySource.functionBody("readPeerKeysWithRetry"),
                attemptBody = rewritten,
                readyBody = retrySource.functionBody("peerKeyRuntimeReady"),
                alertsBody = retrySource.functionBody("readPeerKeyAlerts"),
            )
        }
    }

    /** Adversarial probes confirm branch copy, IME chain, backtick default, and scroll gate fail closed. */
    @Test fun uiSurfaceNegativeProbesFailClosed() {
        val inviteSource = appModuleSource(INVITE_KEY_CHECK_PATH)
        val previewSource = appModuleSource(INVITE_PREVIEW_PATH)
        val warningSource = appModuleSource(PEER_KEY_WARNING_PATH)
        val scaffoldSource = appModuleSource(FOCUSED_SCAFFOLD_PATH)

        assertFailsWithMessage("CHECKING branch") {
            val swapped =
                inviteSource
                    .functionBody("InviteKeyExplanation")
                    .replace("R.string.peer_key_checking", "R.string.peer_key_retry") +
                    "\nval decoy = \"R.string.peer_key_checking\""
            verifyInviteKeyExplanation(swapped)
        }
        assertFailsWithMessage("PinnedBottomActionLayout") {
            val discardedAlsoIme =
                previewSource.replace(
                    ".padding(bottom = bottomInsetDp)",
                    ".also { it.padding(bottom = bottomInsetDp) }",
                )
            verifyInvitationActionsContract(discardedAlsoIme, scaffoldSource)
        }
        assertFailsWithMessage("must not default keyCheck") {
            val backtickDefault =
                previewSource.replace(
                    "keyCheck: InviteKeyCheck,",
                    "`keyCheck`: dev.ipf.whitenoise.android.ui.conversation.InviteKeyCheck = InviteKeyCheck.FAILED,",
                )
            verifyInvitationActionsContract(backtickDefault, scaffoldSource)
        }
        assertFailsWithMessage("if (scrollableHeader)") {
            val unconditionalScroll = previewSource.replace("if (scrollableHeader)", "if (true)")
            verifyInvitationActionsContract(unconditionalScroll, scaffoldSource)
        }
        assertFailsWithMessage("peer_key_check_failed") {
            val commentedOnly =
                warningSource
                    .functionBody("PeerKeyReadFailureCallout")
                    .replace("R.string.peer_key_check_failed", "R.string.peer_key_retry") +
                    "\n// R.string.peer_key_check_failed"
            verifyPeerKeyReadFailureCallout(commentedOnly)
        }
    }

    /** Adversarial probes confirm Surface capHeightBelowTopBar and effectiveGap placement gates fail closed. */
    @Test fun topBarCapAndEffectiveGapNegativeProbesFailClosed() {
        val previewSource = appModuleSource(INVITE_PREVIEW_PATH)
        val scaffoldSource = appModuleSource(FOCUSED_SCAFFOLD_PATH)
        val capCall = "capHeightBelowTopBar(LocalConversationTopBarHeightPx.current)"

        assertFailsWithMessage("Surface modifier") {
            val unusedCap =
                previewSource
                    .replace("modifier = modifier.$capCall,", "modifier = modifier,")
                    .replace(
                        "val scrollableHeader =",
                        "val unused = modifier.$capCall\n            val scrollableHeader =",
                    )
            verifyInvitationActionsContract(unusedCap, scaffoldSource)
        }
        assertFailsWithMessage("effectiveGap") {
            val staleGap =
                previewSource.replace(
                    "headerPlaceable.height + effectiveGap,",
                    "headerPlaceable.height + gapPx,",
                )
            verifyInvitationActionsContract(staleGap, scaffoldSource)
        }
    }

    /** Verifies exact per-file `peerPqKeyAlerts` reference counts across all production flavor source sets. */
    private fun verifyPeerPqKeyAlertsCallCounts(sources: Map<String, String>) {
        val counts =
            sources
                .mapValues { (_, text) -> countPeerPqKeyAlertsReferences(text) }
                .filterValues { it > 0 }
        assertEquals(
            "Every peerPqKeyAlerts call or reference in production source must stay pinned to its owning funnel",
            mapOf(
                PEER_KEY_RETRY_PATH to 1,
                PEER_KEY_CHANGES_PATH to 1,
            ),
            counts,
        )
    }

    /** Verifies [rememberInviteKeyCheck] uses the coalesced funnel and maps Unavailable to CHECKING. */
    private fun verifyInviteKeyCheckObserver(body: String) {
        val code = stripCommentsAndStrings(body)
        assertTrue("rememberInviteKeyCheck must call readPeerKeyAlerts", code.contains("readPeerKeyAlerts("))
        assertTrue(
            "rememberInviteKeyCheck must map Unavailable back to CHECKING",
            Regex("""PeerKeyReadResult\.Unavailable\s*->\s*InviteKeyCheck\.CHECKING""").containsMatchIn(code),
        )
    }

    /**
     * Verifies [PeerKeyObserver] reads through [loadPeerKeyPresentation] and [PeerKeyWarningCard] renders the callout.
     */
    private fun verifyPeerKeyObserver(
        observerBody: String,
        loaderBody: String,
        cardBody: String,
    ) {
        val observer = stripCommentsAndStrings(observerBody)
        val loader = stripCommentsAndStrings(loaderBody)
        val card = stripCommentsAndStrings(cardBody)
        assertTrue("PeerKeyObserver must call loadPeerKeyPresentation", observer.contains("loadPeerKeyPresentation("))
        assertTrue("PeerKeyObserver must handle Unavailable", observer.contains("PeerKeyReadResult.Unavailable"))
        assertTrue(
            "PeerKeyWarningCard must render PeerKeyReadFailureCallout",
            card.contains("PeerKeyReadFailureCallout("),
        )
        assertTrue("loadPeerKeyPresentation must call readPeerKeyAlerts", loader.contains("readPeerKeyAlerts("))
        assertTrue(
            "loadPeerKeyPresentation must wrap peerKeyNoticeFromAlerts",
            loader.contains("readPeerKeysWithRetry("),
        )
        assertTrue(
            "loadPeerKeyPresentation must call peerKeyNoticeFromAlerts",
            loader.contains("peerKeyNoticeFromAlerts("),
        )
    }

    /** Verifies [readPeerKeysWithRetry], [runPeerKeyAttempt], [peerKeyRuntimeReady], and [readPeerKeyAlerts]. */
    private fun verifyRetryFunnel(
        retryBody: String,
        attemptBody: String,
        readyBody: String,
        alertsBody: String,
    ) {
        val retry = stripCommentsAndStrings(retryBody)
        val attempt = stripCommentsAndStrings(attemptBody)
        val ready = stripCommentsAndStrings(readyBody)
        val alerts = stripCommentsAndStrings(alertsBody)
        assertTrue("peerKeyRuntimeReady must guard marmotOrNull()", ready.contains("marmotOrNull()"))
        assertTrue("peerKeyRuntimeReady must verify peerKeyOwner", ready.contains("peerKeyOwner("))
        assertTrue("readPeerKeysWithRetry must back off with delay(", retry.contains("delay("))
        assertTrue("runPeerKeyAttempt must use runCatchingCancellable", attempt.contains("runCatchingCancellable"))
        assertTrue("runPeerKeyAttempt must rethrow JVM Errors", attempt.contains("is Error"))
        assertTrue("runPeerKeyAttempt must filter transient errors", attempt.contains("isRetryablePeerKeyReadError("))
        val whenBlock = attempt.bracedBlockAfter("when {")
        val unavailableIdx = whenBlock.indexOf("!runtimeReady()")
        val successIdx = whenBlock.indexOf("result.isSuccess")
        assertTrue(
            "runPeerKeyAttempt must check !runtimeReady() BEFORE result.isSuccess",
            unavailableIdx in 0 until successIdx,
        )
        assertTrue(
            "readPeerKeyAlerts must coalesce through peerKeyChanges.readAlerts",
            alerts.contains("peerKeyChanges.readAlerts("),
        )
        assertTrue(
            "readPeerKeyAlerts must delegate through readPeerKeysWithRetry",
            alerts.contains("readPeerKeysWithRetry("),
        )
    }

    /** Verifies each branch of [InviteKeyExplanation] owns its required copy and polite live region. */
    private fun verifyInviteKeyExplanation(body: String) {
        val code = stripCommentsAndStrings(body)
        val checkingArm = branchSlice(code, "InviteKeyCheck.CHECKING", "InviteKeyCheck.BLOCKED")
        val failedArm = branchSlice(code, "InviteKeyCheck.FAILED", "InviteKeyCheck.CLEAR")
        assertTrue(
            "CHECKING branch must render R.string.peer_key_checking",
            checkingArm.contains("R.string.peer_key_checking"),
        )
        assertTrue(
            "CHECKING branch must announce updates via LiveRegionMode.Polite",
            checkingArm.contains("LiveRegionMode.Polite"),
        )
        assertTrue(
            "FAILED branch must render R.string.peer_key_check_failed",
            failedArm.contains("R.string.peer_key_check_failed"),
        )
        assertTrue("FAILED branch must render R.string.peer_key_retry", failedArm.contains("R.string.peer_key_retry"))
        assertTrue(
            "FAILED branch must announce updates via LiveRegionMode.Polite",
            failedArm.contains("LiveRegionMode.Polite"),
        )
    }

    /** Verifies [PeerKeyReadFailureCallout] pairs concise status/failure copy with Retry inside a polite callout. */
    private fun verifyPeerKeyReadFailureCallout(body: String) {
        val code = stripCommentsAndStrings(body)
        assertTrue("PeerKeyReadFailureCallout must use WhiteNoiseCallout", code.contains("WhiteNoiseCallout("))
        assertTrue(
            "PeerKeyReadFailureCallout must render R.string.peer_key_check_failed",
            code.contains("R.string.peer_key_check_failed"),
        )
        assertTrue(
            "PeerKeyReadFailureCallout must render R.string.peer_key_checking",
            code.contains("R.string.peer_key_checking"),
        )
        assertTrue(
            "PeerKeyReadFailureCallout must render R.string.peer_key_retry",
            code.contains("R.string.peer_key_retry"),
        )
        assertTrue(
            "PeerKeyReadFailureCallout must announce updates via LiveRegionMode.Polite",
            code.contains("LiveRegionMode.Polite"),
        )
    }

    /** Verifies explicit invite args, applied IME padding, gated header scrolling, and topBar height capping. */
    private fun verifyInvitationActionsContract(
        source: String,
        scaffoldSource: String,
    ) {
        verifyInvitationActionsSignatureAndWrapper(source)
        val body = stripCommentsAndStrings(source.functionBody("InvitationActions"))
        val surfaceStart = body.indexOf("Surface(")
        assertTrue("InvitationActions must render a Surface", surfaceStart >= 0)
        val surfaceArgs = body.kotlinBlockFrom(body.indexOf('(', surfaceStart), "Surface args", '(', ')')
        val capPattern =
            """modifier\s*=\s*modifier\s*\.capHeightBelowTopBar\(""" +
                """\s*LocalConversationTopBarHeightPx\.current\s*\)"""
        assertTrue(
            "Surface modifier must apply capHeightBelowTopBar strictly below topBar",
            Regex(capPattern).containsMatchIn(surfaceArgs),
        )
        assertTrue(
            "InvitationActions must read both navigationBars and ime bottom insets",
            body.contains("WindowInsets.navigationBars.getBottom(") && body.contains("WindowInsets.ime.getBottom("),
        )
        val boxStart = body.indexOf("BoxWithConstraints(")
        assertTrue("InvitationActions must use BoxWithConstraints", boxStart >= 0)
        val boxParen = body.indexOf('(', boxStart)
        val boxArgs = body.kotlinBlockFrom(boxParen, "BoxWithConstraints args", '(', ')')
        val boxBody =
            body.kotlinBlockFrom(boxParen + boxArgs.length, "BoxWithConstraints body", searchForOpening = true)
        val pinnedStart = boxBody.indexOf("PinnedBottomActionLayout(")
        assertTrue("InvitationActions must invoke PinnedBottomActionLayout directly", pinnedStart >= 0)
        val pinnedArgs = boxBody.kotlinBlockFrom(boxBody.indexOf('(', pinnedStart), "Pinned args", '(', ')')
        val insetPadPattern =
            """modifier\s*=\s*Modifier(?:\s*\.[a-zA-Z0-9_]+\([^(){}]*\))*""" +
                """\s*\.padding\(\s*bottom\s*=\s*bottomInsetDp\s*\)"""
        assertTrue(
            "PinnedBottomActionLayout modifier must apply .padding(bottom = bottomInsetDp) directly",
            Regex(insetPadPattern).containsMatchIn(pinnedArgs),
        )
        assertTrue(
            "InvitationActions must defer compact controls and dismiss keyboard when IME leaves insufficient height",
            boxBody.contains("inviteBottomInsetLayout(") &&
                boxBody.contains("if (deferredForIme) keyboard?.hide()") &&
                boxBody.contains("if (deferredForIme) return@BoxWithConstraints"),
        )
        assertTrue(
            "InvitationActions must gate .fadingVerticalScroll() with if (scrollableHeader)",
            Regex("""if\s*\(\s*scrollableHeader\s*\)\s*\{[^}]*\.fadingVerticalScroll\(\)""").containsMatchIn(boxBody),
        )
        verifyPinnedLayoutAndScaffold(source, scaffoldSource)
    }

    /** Verifies [PinnedBottomActionLayout] zeroes effectiveGap and [FocusedMessageScaffold] exports topBar height. */
    private fun verifyPinnedLayoutAndScaffold(
        source: String,
        scaffoldSource: String,
    ) {
        val layoutBody = stripCommentsAndStrings(source.functionBody("PinnedBottomActionLayout"))
        assertTrue(
            "PinnedBottomActionLayout must zero effectiveGap when header height is 0",
            layoutBody.contains("val effectiveGap = if (headerPlaceable.height > 0) gapPx else 0"),
        )
        assertTrue(
            "PinnedBottomActionLayout must use effectiveGap in totalHeight",
            Regex("""val\s+totalHeight\s*=[^\n]*\beffectiveGap\b""").containsMatchIn(layoutBody),
        )
        assertTrue(
            "PinnedBottomActionLayout must use effectiveGap in placeRelative",
            Regex("""actionsPlaceable\.placeRelative\([\s\S]*\beffectiveGap\b[\s\S]*\)""").containsMatchIn(layoutBody),
        )
        val scaffoldBody = stripCommentsAndStrings(scaffoldSource.functionBody("FocusedMessageScaffold"))
        assertTrue(
            "FocusedMessageScaffold must provide LocalConversationTopBarHeightPx",
            scaffoldBody.contains("LocalConversationTopBarHeightPx provides"),
        )
    }

    /** Verifies [InvitationActions] forbids default keyCheck/retryKeys and wrapper wires both plus IME hide. */
    private fun verifyInvitationActionsSignatureAndWrapper(source: String) {
        val stripped = stripCommentsAndStrings(source)
        val signatureStart = stripped.indexOf("fun InvitationActions(")
        assertTrue("Missing InvitationActions signature", signatureStart >= 0)
        val params =
            stripped.kotlinBlockFrom(
                openDelimiter = stripped.indexOf('(', signatureStart),
                description = "InvitationActions parameters",
                opening = '(',
                closing = ')',
            )
        assertFalse(
            "InvitationActions must not default keyCheck",
            Regex("""`?keyCheck`?\s*:\s*[\w.]*InviteKeyCheck\s*=""").containsMatchIn(params),
        )
        assertFalse(
            "InvitationActions must not default retryKeys",
            Regex("""`?retryKeys`?\s*:\s*\(\s*\)\s*->\s*[\w.]*Unit\s*=""").containsMatchIn(params),
        )
        val wrapper = stripCommentsAndStrings(source.functionBody("ConversationInviteActions"))
        assertTrue(
            "ConversationInviteActions must dismiss leftover keyboards",
            wrapper.contains("LocalSoftwareKeyboardController.current") && wrapper.contains("?.hide()"),
        )
        assertTrue(
            "ConversationInviteActions must pass rememberInviteKeyCheck",
            wrapper.contains("keyCheck = rememberInviteKeyCheck("),
        )
        assertTrue(
            "ConversationInviteActions must pass peerKeyChanges::invalidate",
            wrapper.contains("retryKeys = appState.peerKeyChanges::invalidate"),
        )
    }

    /** Slices one `when` arm between [armLabel] and [nextArmLabel], failing closed if either marker is absent. */
    private fun branchSlice(
        code: String,
        armLabel: String,
        nextArmLabel: String,
    ): String {
        val start = code.indexOf(armLabel)
        val end = code.indexOf(nextArmLabel, start.coerceAtLeast(0))
        assertTrue("Missing when branch $armLabel..$nextArmLabel", start >= 0 && end > start)
        return code.substring(start, end)
    }

    /** Asserts that [block] throws an [AssertionError] naming [expectedMessage]. */
    private fun assertFailsWithMessage(
        expectedMessage: String,
        block: () -> Unit,
    ) {
        val error = assertThrows(AssertionError::class.java, block)
        assertTrue(
            "Expected assertion naming '$expectedMessage', got '${error.message}'",
            error.message.orEmpty().contains(expectedMessage),
        )
    }

    private companion object {
        const val INVITE_KEY_CHECK_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/InviteKeyCheck.kt"
        const val INVITE_PREVIEW_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/InvitePreview.kt"
        const val PEER_KEY_WARNING_PATH = "src/main/java/dev/ipf/whitenoise/android/ui/common/PeerKeyWarning.kt"
        const val PEER_KEY_CHANGES_PATH = "src/main/java/dev/ipf/whitenoise/android/state/PeerKeyChanges.kt"
        const val PEER_KEY_RETRY_PATH = "src/main/java/dev/ipf/whitenoise/android/state/PeerKeyReadResult.kt"
        const val FOCUSED_SCAFFOLD_PATH =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/ActionMenuBackdropBlur.kt"
    }
}
