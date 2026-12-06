package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #3310: every entry point reaches MDK's forget only through the one journaled boundary, never a
 * second native call site, and the confirmation and bulk wiring that no behavior test drives stay pinned here. Where
 * abandonment is offered is owned by `ChatAbandonmentEligibilityTest`, `GroupDetailsAbandonmentTest` and
 * `ChatContextMenuScreenshotTest`, and the forget paths by `LocalGroupDeleteAbandonmentTest`.
 */
class GroupAbandonmentCoverageTest {
    /** The confirmation fixes the acting account and the exact conversation before anything is submitted. */
    @Test
    fun confirmationCapturesTheAccountAndConversation() {
        val request = detailsScreenSource().functionBody("requestAbandonment")
        listOf("accountRef = account", "groupIdHex = controller.group.groupIdHex", "isDm = isDm")
            .forEach { assertTrue("Group Details review must capture $it", it in request) }
        val screen = detailsScreenSource()
        assertTrue(
            "the review opens only for the conversation's own account while it is active",
            "abandonmentAccount(controller.boundAccountRef, appState.activeAccountRef) ?: return" in request,
        )
        assertTrue(
            "the confirm re-checks the conversation's account against the active one",
            "abandonment.targets(actingAccount, controller.group.groupIdHex)" in screen,
        )
        val dialog = source("ui/group/GroupDetailsResetControl.kt")
        assertTrue(
            "the dialog uses the captured account's shared review identity",
            "GroupActingAccountIdentity(appState, it.accountRef" in dialog,
        )
        assertTrue("the dialog names the conversation", "target.conversationTitle" in dialog)
        assertTrue("confirm is disabled while the forget runs", "enabled = !running" in dialog)
        val chatHost = source("ui/chats/ChatAbandonment.kt")
        assertEquals("every surface shares one confirmation", 3, sharedDialogUses())
        assertTrue(
            "chat-list confirm closes before submitting and fences its captured owner",
            chatHost.indexOf("onDismiss()") < chatHost.indexOf("request.owner.isCurrent(appState, controller)"),
        )
        assertTrue("a chat already being removed is never submitted twice", "busyChats.add(groupId)" in chatHost)
    }

    /**
     * The chat-list bulk action opens only for a selection with a group that offers abandonment, through the captured
     * departure request and its busy set, and its batch runs the abandonment steps. The steps themselves are owned by
     * `LocalGroupDeleteAbandonmentTest`.
     */
    @Test
    fun bulkAbandonmentOpensTheAbandonmentBatch() {
        val selectionBar = source("ui/chats/ChatsBottomBarSlot.kt")
        val forgetGate = selectionBar.substringAfter("val abandonableSelection =").substringBefore("?.map")
        assertTrue("the bulk forget is for selections with a group", "!item.isDm()" in forgetGate)
        val selection = selectionBar.substringAfter("abandonLabel =").substringBefore("onAddToFolder =")
        assertTrue("only a selection that offers it", "offerLocalAbandonment(" in selection)
        assertTrue("the busy set fences duplicate taps", "leavingAndDeleting" in selection)
        assertTrue("the captured request owns the batch", "PendingChatDeparture(" in selection)
        assertTrue("the batch abandons", "abandon = true" in selection)
        assertTrue("no review without an acting account", "controller.accountRef != null" in selection)
        val dialog = source("ui/chats/ChatDepartureBatchDialog.kt")
        assertTrue("the batch uses the abandonment steps", "abandonmentDepartureCallbacks(controller" in dialog)
        assertTrue("an identity-less review closes instead", "abandonmentTargets.isEmpty()" in dialog)
    }

    /**
     * The native forget has exactly one call site, so no surface can bypass the journal or its cleanup. Any call that
     * passes an argument counts, whatever it is named, while declarations and the controller's argument-free
     * `forgetGroupLocal()` do not.
     */
    @Test
    fun nativeForgetHasOneJournaledCallSite() {
        val callSites =
            mainRoot()
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> nativeForgetCalls(file.readText()).map { line -> "${file.name}:$line" } }
                .toList()
        assertEquals("exactly one native forget call site, found $callSites", 1, callSites.size)
        assertTrue("the call site is the journaled boundary", callSites.single().startsWith("GroupLocalRemoval.kt:"))
    }

    /** The detector matches calls with any argument, including a multi-line one, and skips declarations. */
    @Test
    fun nativeForgetDetectorMatchesAnyArgumentAndSkipsDeclarations() {
        val source =
            """
            fun MarmotInterface.forgetGroupLocal(account: String, group: String) = Unit
            suspend fun forgetGroupLocal(): Boolean = true
            val a = forgetGroupLocal(accountRef, groupIdHex)
            val b = marmot.forgetGroupLocal(
                account = other,
            )
            val c = controller.forgetGroupLocal()
            """.trimIndent()
        assertEquals(listOf(3, 4), nativeForgetCalls(source))
    }

    /** The chat list offers the row action only through its captured, reviewed request. */
    @Test
    fun chatListRowActionOpensTheReviewedRequest() {
        val screen = source("ui/chats/ChatsScreen.kt")
        val menu = source("ui/chats/ChatListRowContent.kt").substringAfter("onAbandon =").substringBefore("onDismiss =")
        assertTrue("the menu captures its row and owner", "PendingChatAbandonment.capture(item" in menu)
        assertTrue("the host shares the departure busy set", "busyChats = leavingAndDeleting" in screen)
    }

    /** One-based lines of every `forgetGroupLocal` call that passes an argument, skipping `fun` declarations. */
    private fun nativeForgetCalls(source: String): List<Int> =
        NATIVE_FORGET_CALL
            .findAll(source)
            .filterNot { call ->
                val lineStart = source.lastIndexOf('\n', call.range.first) + 1
                FORGET_DECLARATION_PREFIX.containsMatchIn(source.substring(lineStart, call.range.first))
            }.map { call -> source.substring(0, call.range.first).count { it == '\n' } + 1 }
            .toList()

    /** How many entry-point sources compose the one shared confirmation. */
    private fun sharedDialogUses(): Int =
        listOf(
            "ui/group/GroupDetailsReviewDialogs.kt",
            "ui/chats/ChatAbandonment.kt",
            "ui/chats/ChatDepartureBatchDialog.kt",
        ).count {
            SHARED_ABANDONMENT_DIALOG_CALL.containsMatchIn(source(it))
        }

    /** Reads one production source relative to the app package root. */
    private fun detailsScreenSource(): String = File(mainRoot(), "ui/group/GroupDetailsScreen.kt").motionOwnerSource()

    private fun source(relative: String): String = File(mainRoot(), relative).readText()

    /** The production package root, whether Gradle runs from the module or the repository. */
    private fun mainRoot(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android"),
            File("app/src/main/java/dev/ipf/whitenoise/android"),
        ).firstOrNull { it.exists() } ?: error("Missing main source root")

    private companion object {
        val SHARED_ABANDONMENT_DIALOG_CALL =
            Regex("""(?m)^\s*(?:GroupAbandonmentDialog|GroupAbandonmentReviewDialog)\(""")
        val NATIVE_FORGET_CALL = Regex("""\bforgetGroupLocal\(\s*[^)\s]""")
        val FORGET_DECLARATION_PREFIX = Regex("""\bfun\s+(?:[\w.<>]+\.)?$""")
    }
}
