package dev.ipf.whitenoise.android.ui.group

import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.ScriptedRosterNative
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.memberAdministrationTestGroup
import dev.ipf.whitenoise.android.state.warmNpubsBlocking
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.robolectric.Shadows.shadowOf

/** The real Members page over a scripted native group, with the steps the selection tests share. */
abstract class GroupMemberSelectionPageTest : ShotsComposeV2Test() {
    internal lateinit var native: ScriptedRosterNative
        private set
    internal lateinit var controller: ConversationController
        private set

    /** How often the page asked to be closed. */
    protected var backs = 0
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Stops work a test left behind, so it never reaches the next one. */
    @After fun tearDown() {
        scope.cancel()
        if (::controller.isInitialized) controller.onCleared()
    }

    /** Opens the Members page of a group that holds [others] beside this account. */
    internal fun open(
        others: List<String>,
        admins: List<String> = listOf(SELF),
        look: ShotsLook = ShotsLook.Light,
    ) {
        prepare(others, admins)
        composeRule.setThemedContent(look) { Page() }
        composeRule.waitForIdle()
    }

    /** The real Members page, opened the way the chat opens it. */
    @Composable
    protected fun Page() {
        GroupDetailsScreen(controller.appState, controller, { backs++ }, {}, autoOpenMembers = true)
    }

    /** Builds the controller on a scripted native group and reads its member list once. */
    protected fun prepare(
        others: List<String>,
        admins: List<String>,
    ) {
        native = ScriptedRosterNative(listOf(SELF) + others, self = SELF, accountRef = ACCOUNT_REF)
        native.admins = admins
        native.npubs = mapOf(NAMELESS to NAMELESS_NPUB)
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { it },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = native.runtime(),
                profileReader = { id ->
                    val name = nameOf(id).takeUnless { id == NAMELESS }
                    UserProfileMetadataFfi(name, null, null, null, null, null, null)
                },
                profileDisplayNameReader = { null },
            )
        val members =
            native.roster.map { id ->
                AppGroupMemberRecordFfi(id, ACCOUNT_REF.takeIf { id == SELF }, id == SELF)
            }
        controller =
            ConversationController(
                appState = state,
                initialGroup = memberAdministrationTestGroup(admins),
                initialMemberSnapshot = GroupMemberSnapshot(members),
                groupRosterReader = { _, id -> roster(id) },
            )
        val read =
            scope.launch {
                controller.retryMembers()
                state.warmProfilePresentationsBlocking(native.roster)
                state.warmNpubsBlocking(native.roster)
            }
        settle { read.isCompleted }
        assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
    }

    /** The scripted group as the member list read returns it. */
    private fun roster(groupIdHex: String): GroupRosterFfi {
        val details = native.state().details
        return GroupRosterFfi(
            groupIdHex,
            details.members,
            1uL,
            1uL,
            SelfMembershipFfi.MEMBER,
            details.members.size.toUInt(),
            GroupLifecycleStateFfi.STABLE,
        )
    }

    /** Another device changes the member list and this one reads it. */
    protected fun rosterBecomes(ids: List<String>) {
        native.roster = ids
        scope.launch { controller.retryMembers() }
        settle { controller.members.map { it.memberIdHex }.toSet() == ids.toSet() }
    }

    /** Another admin takes this account's rights away or gives them back. */
    protected fun administersNow(admin: Boolean) {
        native.admins = if (admin) listOf(SELF, ANA) else listOf(ANA)
        composeRule.runOnIdle { controller.group = controller.group.copy(admins = native.admins) }
        composeRule.waitForIdle()
    }

    /** Waits for work on the main looper and in native until [condition] holds. */
    protected fun settle(condition: () -> Boolean) {
        composeRule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    /** The tappable part of [memberIdHex]'s card. */
    protected fun row(memberIdHex: String): SemanticsNodeInteraction {
        val inCard = hasAnyAncestor(hasTestTag(rowTag(memberIdHex)))
        return composeRule.onNode(inCard and hasClickAction())
    }

    /** Holds [memberIdHex]'s row until selection starts. */
    protected fun hold(memberIdHex: String) {
        row(memberIdHex).performTouchInput { longClick() }
    }

    /** Scrolls to [memberIdHex]'s row and taps it, which ticks or unticks it while selecting. */
    protected fun tick(memberIdHex: String) {
        composeRule.onNodeWithTag(LIST).performScrollToKey(memberIdHex)
        row(memberIdHex).performClick()
    }

    /** Asserts the page title, which is the number of people ticked. */
    protected fun count(expected: String) {
        composeRule.onNodeWithTag(COUNT).assertTextEquals(expected)
    }

    /** Picks each of [choices] in the sort and filter menu, which stays open until Back. */
    internal fun chooseView(vararg choices: Enum<*>) {
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        choices.forEach { composeRule.onNodeWithTag(memberListViewMenuItemTag(it)).performClick() }
        Espresso.pressBack()
        composeRule.waitForIdle()
    }

    /**
     * The actions TalkBack lists on [memberIdHex]'s row, by label, each performed the way TalkBack performs it. They
     * come from the row's accessibility node, because the merged semantics also hold actions of the title inside the
     * row, which that node does not have.
     */
    protected fun rowActions(memberIdHex: String): Map<String, () -> Boolean> {
        val node = row(memberIdHex).fetchSemanticsNode()
        val provider = (node.root as ViewRootForTest).view.accessibilityNodeProvider
        val info = composeRule.runOnIdle { checkNotNull(provider.createAccessibilityNodeInfo(node.id)) }
        return info.actionList
            .filter { it.label != null }
            .associate { it.label.toString() to { provider.performAction(node.id, it.id, null) } }
    }

    /** Opens the confirmation for everyone ticked. */
    protected fun openReview() {
        composeRule.onNodeWithTag(REMOVE).performClick()
        composeRule.onNodeWithTag(CONFIRM).assertExists()
    }

    /** Opens the confirmation and confirms it. */
    protected fun confirm() {
        openReview()
        composeRule.onNodeWithTag(CONFIRM).performClick()
    }

    /** The confirmation's row for [name] that also shows every one of [notes]. */
    protected fun inReview(
        name: String,
        vararg notes: String,
    ): SemanticsNodeInteraction {
        val row = hasAnyAncestor(hasTestTag(PEOPLE)) and hasText(name)
        return composeRule.onNode(notes.fold(row) { matcher, note -> matcher and hasText(note) })
    }

    protected companion object {
        const val START = "chat_info.member_selection.start"
        const val COUNT = "chat_info.member_selection.count"
        const val REMOVE = "chat_info.member_selection.remove"
        const val PEOPLE = "chat_info.member_selection.people"
        const val CONFIRM = "chat_info.member_selection.confirm"
        const val LIST = "chat_info.members_list"
        const val ACCOUNT_REF = "account-a"
        val SELF = "0a".repeat(32)
        val ANA = "a1".repeat(32)
        val BEN = "b2".repeat(32)
        val CLEO = "c3".repeat(32)

        /** Someone without a profile name, whose row is titled by [NAMELESS_NPUB] in short form. */
        val NAMELESS = "aa".repeat(32)
        const val NAMELESS_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val NAMES = mapOf(SELF to "Me", ANA to "Ana", BEN to "Ben", CLEO to "Cleo")
        val ownRow = hasAnyAncestor(hasTestTag(rowTag(SELF)))

        /** Test tag of [memberIdHex]'s card. */
        fun rowTag(memberIdHex: String) = "chat_info.member.$memberIdHex"

        /** The profile name every test member has. */
        fun nameOf(memberIdHex: String): String = NAMES[memberIdHex] ?: "Person ${memberIdHex.takeLast(4)}"
    }
}
