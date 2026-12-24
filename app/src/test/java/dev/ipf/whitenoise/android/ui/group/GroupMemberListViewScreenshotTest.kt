package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** The full Members page's filters and warning on the real Group Details screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMemberListViewScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var focusManager: FocusManager

    @Test
    fun roleFilterNarrowsTheRosterAndClearAllRestoresTheDefaultOrder() {
        // Not signed in to a runtime, so MDK has given this admin no linked-device answer.
        render(fixture(), dark = true, amoled = true)
        openMembersPage()
        assertRows(DEFAULT_ORDER)
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).assert(selected(false))
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberDeviceFilter.AnyStatus)).assertIsEnabled()
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberDeviceFilter.Ready)).assertIsNotEnabled()
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberDeviceFilter.NeedsUpdate)).assertIsNotEnabled()
        composeRule.onNodeWithText("Linked-device status unavailable").assertExists()
        captureScreenRoboImage("src/test/snapshots/group_member_list_view_menu_amoled.png")
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberRoleFilter.Admins)).performClick()
        // The menu stays open for a second choice; Back closes it.
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberSort.NameDescending)).performClick()
        Espresso.pressBack()
        composeRule.waitForIdle()
        assertRows(listOf(SELF, ZED, ADA))
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).assert(selected(true))
        composeRule.onNodeWithContentDescription("Sort and filter, 2 active").assertExists()
        composeRule.onNodeWithContentDescription("Remove filter: Admins").assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_list_view_admins_amoled.png")
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_CLEAR_TAG).performClick()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_CHIPS_TAG).assertDoesNotExist()
        assertRows(DEFAULT_ORDER)
    }

    @Test
    fun searchRanksNamesInsideTheFilterAndAnEmptyResultKeepsItsReset() {
        render(fixture(), dark = true, rtl = true, fontScale = 2f)
        openMembersPage()
        chooseFromMenu(memberListViewMenuItemTag(GroupMemberRoleFilter.Members))
        composeRule.onNodeWithContentDescription("Search members").performClick()
        composeRule.onNodeWithTag(SEARCH).performTextReplacement("bob")
        assertRows(listOf(BOB, BOBBY, ALICE))
        composeRule.onNodeWithTag(SEARCH).performTextReplacement("ada")
        composeRule.onNodeWithTag("chat_info.member_no_matches").assertExists()
        composeRule.runOnIdle { focusManager.clearFocus() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_list_view_empty_rtl_large_dark.png")
        composeRule.onNodeWithContentDescription("Remove filter: Regular members").performClick()
        assertRows(listOf(ADA))
    }

    @Test
    fun nameSortAppliesOnlyToTheFullPageAndResetsWhenItCloses() {
        render(fixture())
        // The five-row preview has no sort or filter control.
        composeRule.onNodeWithTag("chat_info.all_members").performScrollTo()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).assertDoesNotExist()
        openMembersPage()
        chooseFromMenu(memberListViewMenuItemTag(GroupMemberSort.NameAscending))
        assertRows(listOf(SELF, ADA, ALICE, BOB, BOBBY, CARMEN, DMITRI, ZED))
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_list_view_name_light.png")
        Espresso.pressBack()
        composeRule.waitForIdle()
        openMembersPage()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_CHIPS_TAG).assertDoesNotExist()
        assertRows(DEFAULT_ORDER)
    }

    @Test
    fun aRoleChangeMovesTheMemberIntoItsNameOrderInsideTheFilter() {
        val current = fixture()
        render(current)
        openMembersPage()
        chooseFromMenu(memberListViewMenuItemTag(GroupMemberRoleFilter.Admins))
        assertRows(listOf(SELF, ADA, ZED))
        composeRule.runOnIdle { current.controller.group = current.controller.group.copy(admins = ADMINS + CARMEN) }
        assertRows(listOf(SELF, ADA, CARMEN, ZED))
        // The menu offers Clear all while a choice is active, like the chat search filter menu, and closes on it.
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_MENU_CLEAR_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_MENU_CLEAR_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_CHIPS_TAG).assertDoesNotExist()
        assertRows(listOf(SELF, ADA, CARMEN, ZED, ALICE, BOB, BOBBY, DMITRI))
    }

    /** An admin filters by MDK's answer and taps a warning for its reason. Losing the role removes both. */
    @Test
    fun deviceFiltersAndWarningUseTheMembersRoster() {
        val current = fixture { DEVICE_READINESS }
        render(current, dark = true, amoled = true)
        openMembersPage()
        waitForDeviceWarning("Ada", UPDATE_REASON)
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        composeRule.waitForIdle()
        captureScreenRoboImage("src/test/snapshots/group_member_device_filter_menu_amoled.png")
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberDeviceFilter.NeedsUpdate)).performClick()
        Espresso.pressBack()
        assertRows(listOf(ADA))
        composeRule.onNodeWithContentDescription("Remove filter: Needs sync or update").assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_device_filter_update_amoled.png")
        composeRule.onNodeWithContentDescription("Ada: $UPDATE_REASON").performClick()
        composeRule.onNodeWithText(UPDATE_REASON).assertExists()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_member_device_warning_amoled.png")
        composeRule.onNodeWithText("OK").performClick()

        chooseFromMenu(memberListViewMenuItemTag(GroupMemberDeviceFilter.Ready))
        assertRows(listOf(ZED, ALICE, BOBBY, CARMEN, DMITRI))
        composeRule.runOnIdle { current.controller.group = current.controller.group.copy(admins = ADMINS - SELF) }
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_CHIPS_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Ada: $UPDATE_REASON").assertDoesNotExist()
        assertRows(DEFAULT_ORDER)
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(memberListViewMenuItemTag(GroupMemberDeviceFilter.Ready)).assertDoesNotExist()
    }

    /** At large text in RTL the warning is a full touch target, and only the rest of the row opens the profile. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w320dp-h600dp-mdpi")
    fun warningTapShowsTheReasonWithoutOpeningTheProfile() {
        val current = fixture { DEVICE_READINESS }
        render(current, dark = true, rtl = true, fontScale = 2f)
        openMembersPage()
        waitForDeviceWarning("Ada", UPDATE_REASON)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_device_row_rtl_large_dark.png")
        composeRule
            .onNodeWithContentDescription("Ada: $UPDATE_REASON")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performTouchInput { click() }
        composeRule.onNodeWithText(UPDATE_REASON).assertExists()
        composeRule.runOnIdle { assertNull(current.state.pendingProfileNpub) }
        val dialog = "src/test/snapshots/group_member_device_warning_rtl_large_dark.png"
        composeRule.onNode(isDialog()).captureRoboImage(dialog)
        composeRule.onNodeWithText("OK").performClick()
        composeRule.onNodeWithText("Ada", useUnmergedTree = true).performTouchInput { click() }
        composeRule.runOnIdle { assertNotNull(current.state.pendingProfileNpub) }
    }

    /** Leaving and reopening during a held refresh shows the last warnings until the new answer replaces them. */
    @Test
    fun warningsStayThroughAHeldRefreshAcrossBackAndReopen() {
        val refreshed = CompletableDeferred<AccountDevicesReadinessFfi>()
        var reads = 0
        val current = fixture { if (reads++ == 0) DEVICE_READINESS else refreshed.await() }
        val open = mutableStateOf(true)
        render(current, open = open)
        openMembersPage()
        waitForDeviceWarning("Ada", UPDATE_REASON)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_member_device_row_light.png")

        composeRule.runOnIdle { current.controller.accountDevicesGroupRevision++ }
        composeRule.runOnIdle { open.value = false }
        composeRule.runOnIdle { open.value = true }
        openMembersPage()
        composeRule.onNodeWithContentDescription("Ada: $UPDATE_REASON").assertExists()
        composeRule.runOnIdle { assertEquals(2, reads) }

        val replacement = AccountDevicesBlockerFfi(ADA, AccountDevicesBlockFfi.NEEDS_REPLACEMENT)
        composeRule.runOnIdle { refreshed.complete(DEVICE_READINESS.copy(blockingAccounts = listOf(replacement))) }
        waitForDeviceWarning("Ada", "A device needs to rejoin this chat.")
        composeRule.onNodeWithContentDescription("Ada: $UPDATE_REASON").assertDoesNotExist()
    }

    /** Waits for the scripted answer to reach the member row. */
    private fun waitForDeviceWarning(
        member: String,
        reason: String,
    ) {
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithContentDescription("$member: $reason").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun chooseFromMenu(itemTag: String) {
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(itemTag).performClick()
        Espresso.pressBack()
        composeRule.waitForIdle()
    }

    private fun openMembersPage() {
        composeRule.onNodeWithTag("chat_info.all_members").performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** Member rows in list order, read from their tags so offscreen lazy rows are not required. */
    private fun assertRows(expected: List<String>) {
        composeRule.waitForIdle()
        val shown =
            composeRule
                .onAllNodes(memberRow)
                .fetchSemanticsNodes()
                .mapNotNull { node ->
                    node.config
                        .getOrNull(SemanticsProperties.TestTag)
                        ?.removePrefix(ROW_TAG_PREFIX)
                        ?.takeIf { it.length == 64 }
                }
        assertEquals(expected, shown)
    }

    private val memberRow =
        SemanticsMatcher("member row") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(ROW_TAG_PREFIX) == true
        }

    private fun selected(value: Boolean) = SemanticsMatcher.expectValue(SemanticsProperties.Selected, value)

    @OptIn(ExperimentalMaterial3Api::class)
    private fun render(
        fixture: Fixture,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        open: State<Boolean> = mutableStateOf(true),
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(1f, fontScale),
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    focusManager = LocalFocusManager.current
                    // Native press ripples use Android time independently of the Compose clock.
                    CompositionLocalProvider(LocalRippleConfiguration provides null) {
                        if (open.value) {
                            GroupDetailsScreen(fixture.state, fixture.controller, onBack = {}, onLeft = {})
                        }
                    }
                }
            }
        }
    }

    /** A warmed roster and profiles. Only with [readiness] does the group have a runtime to ask for one. */
    private fun fixture(readiness: (suspend () -> AccountDevicesReadinessFfi)? = null): Fixture {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = listOf(account()),
                activeAccountRef = "account-a",
                initialMarmotRuntime = readiness?.let(::deviceReadinessRuntime),
                profileReader = { key ->
                    NAMES[key]?.let { UserProfileMetadataFfi(it, null, null, null, null, null, null) }
                },
                profileDisplayNameReader = { null },
            )
        val members = DEFAULT_ORDER.shuffled(java.util.Random(4895))
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group(readiness != null),
                initialMemberSnapshot =
                    GroupMemberSnapshot(members.map { AppGroupMemberRecordFfi(it, null, it == SELF) }),
                groupRosterReader = { _, id ->
                    GroupRosterFfi(
                        id,
                        members.map(::memberDetails),
                        1uL,
                        1uL,
                        SelfMembershipFfi.MEMBER,
                        members.size.toUInt(),
                        GroupLifecycleStateFfi.STABLE,
                    )
                },
            )
        awaitFixture {
            controller.retryMembers()
            state.warmProfilePresentationsBlocking(members)
        }
        return Fixture(state, controller)
    }

    /** Answers only the linked-device question, through the suspend call the app makes. */
    private fun deviceReadinessRuntime(readiness: suspend () -> AccountDevicesReadinessFfi): AppMarmotRuntime {
        val api = MarmotInterface::class.java
        val native =
            Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "toString" -> "member-readiness-native"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "accountDevicesActivation" -> {
                        @Suppress("UNCHECKED_CAST")
                        val continuation = checkNotNull(args).last() as Continuation<AccountDevicesReadinessFfi>
                        readiness.startCoroutineUninterceptedOrReturn(continuation)
                    }
                    "npub" -> "npub1" + (args?.firstOrNull() as String)
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return AppMarmotRuntime("member-readiness", native)
    }

    private fun <T> awaitFixture(block: suspend CoroutineScope.() -> T): T {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + Dispatchers.Main.immediate)
        val task = scope.async(block = block)
        try {
            composeRule.waitUntil(5_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                task.isCompleted
            }
            return runBlocking { task.await() }
        } finally {
            owner.cancel()
            composeRule.waitUntil(5_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                owner.isCompleted
            }
        }
    }

    private fun account() =
        AccountSummaryFfi(
            label = "account-a",
            accountIdHex = SELF,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private fun memberDetails(memberHex: String) =
        GroupMemberDetailsFfi(
            memberIdHex = memberHex,
            account = null,
            local = memberHex == SELF,
            isAdmin = memberHex in ADMINS,
            isSelf = memberHex == SELF,
            npub = "",
            displayName = null,
        )

    private class Fixture(
        val state: WhiteNoiseAppState,
        val controller: ConversationController,
    )

    /** Supplies the administrator IDs used to exercise roster filters and role-based sorting. */
    private fun group(deviceReadiness: Boolean): AppGroupRecordFfi =
        StateRecords.groupRecord(
            groupIdHex = "group-sort",
            protocolProfile = if (deviceReadiness) AppProtocolProfileFfi.CURRENT else AppProtocolProfileFfi.LEGACY,
            endpoint = "endpoint",
            name = "Book club",
            admins = ADMINS,
            nostrGroupIdHex = "nostr-group-sort",
            encryptedMedia =
                StateRecords.encryptedMedia(
                    defaultBlobEndpoints = listOf(AppBlobEndpointFfi("blossom-v1", "https://blossom.primal.net")),
                ),
        )

    private companion object {
        const val SEARCH = "chat_info.member_search"
        const val ROW_TAG_PREFIX = "chat_info.member."
        const val UPDATE_REASON = "A device may need to update White Noise and open this chat."
        val SELF = "%064x".format(1)
        val ADA = "%064x".format(2)
        val ZED = "%064x".format(3)
        val ALICE = "%064x".format(4)
        val BOB = "%064x".format(5)
        val BOBBY = "%064x".format(6)
        val CARMEN = "%064x".format(7)
        val DMITRI = "%064x".format(8)
        val ADMINS = listOf(SELF, ADA, ZED)
        val DEVICE_READINESS =
            AccountDevicesReadinessFfi(
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                null,
                listOf(
                    AccountDevicesBlockerFfi(ADA, AccountDevicesBlockFfi.NEEDS_UPDATE),
                    AccountDevicesBlockerFfi(BOB, AccountDevicesBlockFfi.NEEDS_REPLACEMENT),
                ),
            )
        val NAMES =
            mapOf(
                SELF to "Mia",
                ADA to "Ada",
                ZED to "Zed",
                ALICE to "Alice Bobson",
                BOB to "Bob",
                BOBBY to "Bobby",
                CARMEN to "Carmen",
                DMITRI to "Dmitri",
            )

        /** #612: you, admins, then members, each by name. */
        val DEFAULT_ORDER = listOf(SELF, ADA, ZED, ALICE, BOB, BOBBY, CARMEN, DMITRI)
    }
}
