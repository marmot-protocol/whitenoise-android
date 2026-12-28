package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Invariant gate for temporary-banner placement and routing (#3312). */
class TopNoticePlacementCoverageTest {
    /** No production snackbar host is a scaffold's bottom slot or aligned to the bottom of its surface. */
    @Test fun noProductionSnackbarHostSitsAtTheBottom() {
        mainSources().forEach { (path, source) ->
            assertFalse("$path passes a snackbar host to a bottom scaffold slot", "snackbarHost =" in source)
            hostCalls(source).forEach { call ->
                assertFalse("$path aligns a snackbar host to the bottom", "BottomCenter" in call)
                assertFalse("$path pads a snackbar host above the keyboard", "imePadding" in call)
            }
        }
    }

    /** Bottom-specific banner compensation is gone and cannot return under another call site. */
    @Test fun noBottomBannerCompensationRemains() {
        val retired =
            listOf(
                "LocalSnackbarBottomInset",
                "LocalSnackbarContentInset",
                "reserveSnackbarSpace",
                "snackbarContentInset",
                // The standalone scoped composable is gone, the conversation row is the only scoped presenter.
                "ConversationTransientNotice(",
            )
        mainSources().forEach { (path, source) ->
            retired.forEach { name -> assertFalse("$path still uses $name", name in source) }
        }
        val group = mainSource("ui/group/GroupDetailsScreen.kt")
        assertFalse("group notices must not use a bottom bar", "ConversationTransientNotice(" in group)
    }

    /** The root installs exactly one host, gated by app lock, with its fallback slot composed before every screen. */
    @Test fun theRootOwnsOneLockGatedHostAndClaimsFirst() {
        val root = mainSource("ui/WhiteNoiseApp.kt").functionBody("WhiteNoiseApp")
        assertEquals(1, Regex("""TopNoticeHost\(""").findAll(root).count())
        val lockGate = "presentationAllowed = { !appState.appLock.screenVisible }"
        assertTrue("app lock must hide every banner", lockGate in root)
        assertTrue("the host must be provided to the whole app", "LocalTopNoticeHost provides topNoticeHost" in root)
        val timeout = "TopNoticeSnackbarTimeoutEffect(snackbarHostState)"
        assertTrue("snackbars must time out at the root, not only while a slot shows them", timeout in root)
        val fallback = root.indexOf("TopNoticeSlot(Modifier.zIndex(1f)")
        val lockBranch = root.indexOf("if (appState.appLock.screenVisible) {", fallback)
        assertTrue("the root fallback must claim before any screen composes", fallback in 0 until lockBranch)
    }

    @Test fun deviceLinkWindowsUseTheRootHostForReportFeedback() {
        val root = mainSource("ui/WhiteNoiseApp.kt").functionBody("WhiteNoiseApp")
        assertTrue("AppQuestionHosts(appState, topNoticeHost)" in root)
        val questions = mainSource("ui/AppQuestionHosts.kt").functionBody("AppQuestionHosts")
        val provider = "CompositionLocalProvider(LocalTopNoticeHost provides topNoticeHost)"
        val linkScope =
            questions.kotlinBlockFrom(
                openDelimiter = questions.indexOf(provider) + provider.length,
                description = provider,
                searchForOpening = true,
            )
        assertTrue("DeviceLinkRequestHost(" in linkScope)
    }

    /** The shell's slot follows its persistent top strips and precedes the destination and durable bottom controls. */
    @Test fun theShellSlotSitsBetweenItsTopStripsAndTheDestination() {
        val layout = mainSource("ui/WhiteNoiseApp.kt").functionBody("ShellTransientNoticeLayout")
        val strips = layout.indexOf("persistentTopContent()")
        val region = layout.indexOf("TopNoticeRegion(")
        val content = layout.indexOf("content()")
        val bottom = layout.indexOf("persistentBottomContent()")
        assertTrue(strips in 0 until region && region < content && content < bottom)
        assertFalse("nothing temporary may follow the destination", "Notice" in layout.substring(content))
        assertTrue("the shell never renders conversation-scoped notices", "scope = null" in layout)
    }

    /** Scaffold slots sit directly below the top bar, and every opt-out names the slot that replaces it. */
    @Test fun everyScaffoldOptOutHasItsOwnSlot() {
        val scaffoldSource = mainSource("ui/common/WhiteNoiseScaffold.kt")
        val scaffold = scaffoldSource.functionBody("WhiteNoiseScaffold")
        assertTrue("the scaffold's bar slot hosts the banner slot", "ScaffoldTopBarWithNoticeSlot(" in scaffold)
        val barSlot = scaffoldSource.functionBody("ScaffoldTopBarWithNoticeSlot")
        val topBar = barSlot.indexOf("topBar()")
        assertTrue("the slot follows the bar", barSlot.indexOf("TopNoticeSlot()") > topBar && topBar >= 0)
        val insetGuard = "if (bar.height == 0) contentWindowInsets.exclude(consumed).getTop(this) else 0"
        assertTrue(
            "a bar-less scaffold keeps only the top inset no ancestor consumed under the slot",
            insetGuard in barSlot,
        )
        assertTrue("the slot must track what ancestors consumed", "onConsumedWindowInsetsChanged" in barSlot)
        val conversation =
            mainSource("ui/conversation/ConversationScreen.kt") +
                mainSource("ui/conversation/ConversationTranscriptContent.kt")
        assertTrue("topNoticeSlot = false" in conversation)
        val row =
            mainSource("ui/conversation/ConversationTransientNotice.kt")
                .functionBody("ConversationTransientNoticeLayout")
        assertTrue("the conversation row is its slot", "rememberTopNoticeSlot(" in row && "TopNoticeRegion(" in row)
        assertTrue(
            "the conversation opts in only the blocked dictation send notice",
            "?.resId == R.string.dictation_send_blocked" in row &&
                "rememberTopNoticeSlot(overlayInformation = dictationSendBlocked)" in row,
        )
        val rowInUse = "ConversationTransientNoticeLayout(" in conversation
        assertTrue("the conversation's notice layout must stay in use", rowInUse)
        val sideInsets = "consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))"
        assertTrue("the padded conversation row must not pad for side insets twice", sideInsets in conversation)
        val regionBody = mainSource("ui/common/TopNotice.kt").functionBody("TopNoticeRegion")
        val sidePadding = "windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))"
        assertTrue("the region keeps clear of side cutouts and side navigation bars", sidePadding in regionBody)
        val chats = mainSource("ui/chats/ChatsScreen.kt")
        assertTrue("topNoticeSlot = false" in chats)
        val frame = chats.functionBody("ChatListBodyFrame")
        val playback = frame.indexOf("ttsTransport()")
        assertTrue(
            "the list slot follows its playback strip and overlays Information notices",
            frame.indexOf("TopNoticeSlot(overlayInformation = true)") > playback,
        )
        assertTrue("the padded chat-list column must not pad for side insets twice", sideInsets in chats)
        val startup = mainSource("ui/common/StartupScreens.kt")
        assertTrue("a bar-less startup surface relies on the root slot", "topNoticeSlot = false" in startup)
        val sharePicker = mainSource("ui/share/ShareChatPickerFullScreen.kt").functionBody("ShareChatPickerScaffold")
        assertTrue("topNoticeSlot = false" in sharePicker)
        assertTrue("ShareChatPickerTopBar(" in sharePicker)
        val shareTopBar = mainSource("ui/share/ShareChatPickerChrome.kt").functionBody("ShareChatPickerTopBar")
        val shareBar = shareTopBar.indexOf("WhiteNoiseTopBar(")
        val shareSlot = shareTopBar.indexOf("TopNoticeSlot()")
        val shareSnackbars = shareTopBar.indexOf("WhiteNoiseSnackbarHost(")
        assertTrue("the share picker's slot sits under its bar, above its snackbars", shareBar in 0 until shareSlot)
        assertTrue("the share picker's snackbars follow its slot", shareSlot < shareSnackbars)
        val optOuts = mainSources().count { (_, source) -> "topNoticeSlot = false" in source }
        assertEquals("a new opt-out needs a reviewed replacement slot", 4, optOuts)
    }

    /**
     * Every plain material scaffold with a top bar hosts the banner slot under that bar, so a banner never sits
     * above the bar of a surface that bypasses WhiteNoiseScaffold, unless a reasoned opt-out says why it may.
     */
    @Test fun everyPlainScaffoldTopBarHostsTheSlot() {
        val sites =
            mainSources().flatMap { (path, source) ->
                plainScaffoldCalls(source).filter { "topBar =" in it }.map { path to it }
            }
        assertTrue("the gate must see the plain scaffolds it protects", sites.size >= MIN_PLAIN_SCAFFOLD_TOP_BARS)
        sites.forEach { (path, call) ->
            // The slot counts only inside the bar lambda itself, not in the content or a bottom bar.
            val topBar = topBarLambda(call)
            val slotted = "TopNoticeSlot(" in topBar || "ScaffoldTopBarWithNoticeSlot(" in topBar
            val optedOut = PLAIN_SCAFFOLD_OPT_OUT.containsMatchIn(call)
            assertTrue(
                "$path: a plain Scaffold with a top bar needs TopNoticeSlot() inside its topBar lambda, or an " +
                    "opt-out comment of the form '// top-notice-slot opt-out: <reason>' inside the call",
                slotted || optedOut,
            )
        }
    }

    /** The balanced body of one scaffold call's `topBar = { ... }` argument. */
    private fun topBarLambda(call: String): String {
        val open = call.indexOf('{', call.indexOf("topBar ="))
        return call.kotlinBlockFrom(openDelimiter = open, description = "topBar lambda")
    }

    /** A modal claims the banners below its playback strip, so nothing is rendered behind it in the window below. */
    @Test fun modalsClaimTheBannersBelowTheirPlaybackStrip() {
        val dialog = mainSource("ui/conversation/PlaybackDialog.kt").functionBody("PlaybackDialog")
        val strip = dialog.indexOf("PlaybackTransportBar(")
        val region = dialog.indexOf("TopNoticeRegion(")
        val content = dialog.indexOf("content()", region)
        assertTrue("rememberTopNoticeSlot()" in dialog)
        assertTrue(strip in 0 until region && region < content)
    }

    /** Conversation-scoped banners are scoped to the routed conversation's whole subtree, modals included. */
    @Test fun theRoutedConversationScopesItsBanners() {
        val shell = mainSource("ui/navigation/MainShell.kt")
        val open = shell.indexOf("ConversationScope(\n")
        val screen = shell.indexOf("ConversationScreen(", open)
        assertTrue("the scope must wrap the conversation", open >= 0 && screen > open)
        val scope = mainSource("ui/conversation/ConversationScope.kt").functionBody("ConversationScope")
        assertTrue("LocalTopNoticeScope provides ConversationNoticeDestination(accountRef, groupIdHex)" in scope)
    }

    /** Banner placement reads one host decision: the owning slot, its scope, and the lock gate. */
    @Test fun slotsRenderOnlyThroughTheHostDecision() {
        val notice = mainSource("ui/common/TopNotice.kt")
        val region = notice.functionBody("TopNoticeRegion")
        assertTrue("val ownedSlot = slot.takeIf { it.owns }" in region)
        assertTrue("topNoticeFor(notice, owner = ownedSlot != null, scope = scope)" in region)
        val overlayGate =
            region.indexOf("if (ownedSlot != null) {", startIndex = region.indexOf("beforeOverlay?.invoke()"))
        assertTrue(overlayGate in 0 until region.indexOf("AnchoredConfirmationBubble("))
        val owns = notice.substringAfter("fun owns(").substringBefore("\n")
        assertTrue("presentationAllowed() && claims.lastOrNull() === claim" in owns)
    }

    /** Confirmation and Chats Information overlays report zero height and preserve inset ownership (#5094). */
    @Test fun successUsesAZeroHeightOverlayIndependentOfActionableFeedback() {
        val bubbleSource = mainSource("ui/common/ConfirmationBubble.kt")
        val overlay = bubbleSource.functionBody("AnchoredConfirmationBubble")
        assertTrue("a shown overlay must report zero layout height", "layout(width, 0)" in overlay)
        assertTrue(
            "ConfirmationBubble must define TransientNotice.rendersAsAnchoredOverlay",
            "fun TransientNotice.rendersAsAnchoredOverlay(" in bubbleSource,
        )
        assertTrue(
            "screen and media hosts must share the same compact notice rule",
            "kind.canShowBubble(overlayInformation," in bubbleSource &&
                "kind.canShowBubble(overlayInformation = true," in mainSource("ui/common/Snackbar.kt"),
        )
        val noticeSource = mainSource("ui/common/TopNotice.kt")
        val region = noticeSource.functionBody("TopNoticeRegion")
        assertTrue(
            "the overlay follows actionable feedback so it never covers its controls",
            region.indexOf("WhiteNoiseSnackbarHost(") in 0 until region.indexOf("AnchoredConfirmationBubble("),
        )
        assertTrue(
            "the overlay also follows persistent actions",
            region.indexOf("beforeOverlay?.invoke()") in 0 until region.indexOf("AnchoredConfirmationBubble("),
        )
        assertTrue(
            "the overlay keeps horizontal safe-drawing padding and conditional status-bar padding",
            "val bubbleNeedsInset = confirmationNeedsStatusInset && !hasMeasuredNotice" in region &&
                "if (bubbleNeedsInset) Modifier.statusBarsPadding() else Modifier" in region,
        )
        val presents = noticeSource.functionBody("presents")
        assertTrue(
            "measured inset ownership excludes notices presented as zero-height overlays",
            "rendersAsAnchoredOverlay(overlayInformation, context) == false" in presents,
        )
    }

    /** The shared confirmation bubble uses the active pane's safe width rather than a fixed max-width cap (#5228). */
    @Test fun confirmationBubbleUsesAvailablePaneWidthWithoutFixedCap() {
        val bubble = mainSource("ui/common/ConfirmationBubble.kt").functionBody("ConfirmationBubble")
        assertFalse(
            "ConfirmationBubble must size to the active pane's safe width instead of hardcoding widthIn(max = ...)",
            Regex("""\bwidthIn\s*\(""").containsMatchIn(bubble),
        )
        val snackbar = mainSource("ui/common/Snackbar.kt").functionBody("SwipeDismissibleSnackbar")
        assertTrue(
            "media-host confirmations must route through the shared ConfirmationBubble",
            "ConfirmationBubble(" in snackbar,
        )
    }

    /** Material `Scaffold(` calls in one source, as their balanced argument lists, skipping the app's own scaffold. */
    private fun plainScaffoldCalls(source: String): List<String> {
        if (SCAFFOLD_ALIAS in source) return emptyList()
        return Regex("""(?<![A-Za-z])Scaffold\(""")
            .findAll(source)
            .map { match ->
                source.kotlinBlockFrom(
                    openDelimiter = match.range.last,
                    description = "scaffold call",
                    opening = '(',
                    closing = ')',
                )
            }.toList()
    }

    /** Snackbar calls in one source, as their balanced argument lists. */
    private fun hostCalls(source: String): List<String> =
        Regex("""\b(?:WhiteNoiseSnackbarHost|SnackbarHost)\(""")
            .findAll(source)
            .map { match ->
                source.kotlinBlockFrom(
                    openDelimiter = match.range.last,
                    description = "snackbar host call",
                    opening = '(',
                    closing = ')',
                )
            }.toList()

    /** Every production Kotlin source with its path relative to the source root. */
    private fun mainSources(): List<Pair<String, String>> =
        sourceRoot()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(sourceRoot()).path to it.motionOwnerSource() }
            .toList()

    /** One production source by its path below the app package. */
    private fun mainSource(path: String): String = File(sourceRoot(), path).motionOwnerSource()

    /** The app package's source root, from either the module or the repository working directory. */
    private fun sourceRoot(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android"),
            File("app/src/main/java/dev/ipf/whitenoise/android"),
        ).first(File::isDirectory)

    private companion object {
        /** A source that imports the app scaffold under the material name has no plain scaffold calls. */
        const val SCAFFOLD_ALIAS = "WhiteNoiseScaffold as Scaffold"

        /** The reviewed opt-out: a reason is required, so a bare marker never passes. */
        val PLAIN_SCAFFOLD_OPT_OUT = Regex("""// top-notice-slot opt-out: \S.*""")

        /** The plain scaffolds with a top bar known at the time of writing, so a broken search cannot pass (#4054). */
        const val MIN_PLAIN_SCAFFOLD_TOP_BARS = 5
    }
}
