package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.MarmotKitException.TransportClosed
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.DeviceLinkNative
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementNative
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.SignInListState
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.state.withChatProgress
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.profile.ProfileReadiness
import dev.ipf.whitenoise.android.ui.settings.AccountHubGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The roster screen renders MDK's roster truthfully in every read state, and its entry point follows the gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2000dp-mdpi")
class LinkedDevicesContentTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Before the first read finishes the screen says it is loading and shows no empty note. */
    @Test fun beforeTheFirstReadTheScreenIsLoading() {
        content(LinkedDeviceRosterState(refreshing = true))
        compose.onNodeWithTag(LINKED_DEVICES_LOADING_TAG).assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_EMPTY_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_ERROR_TAG).assertDoesNotExist()
    }

    /** An account with nothing linked reads as empty, not as a failure. */
    @Test fun anEmptyRosterSaysNothingIsLinked() {
        content(LinkedDeviceRosterState(roster = LinkedDeviceRoster(null, emptyList(), emptyList())))
        compose.onNodeWithText(context.getString(R.string.linked_devices_empty)).assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_ERROR_TAG).assertDoesNotExist()
    }

    /** A failed first read shows the failure and a retry, never an empty list. */
    @Test fun aFailedFirstReadShowsTheFailureAndNoEmptyNote() {
        var retries = 0
        content(LinkedDeviceRosterState(readFailed = true), onRetry = { retries++ })
        compose.onNodeWithTag(LINKED_DEVICES_ERROR_TAG).assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_EMPTY_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_LOADING_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_RETRY_TAG).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    /** A failed refresh keeps the rows already read beside the failure. */
    @Test fun aFailedRefreshKeepsTheRows() {
        content(fixtureRosterState().copy(readFailed = true))
        compose.onNodeWithTag(LINKED_DEVICES_ERROR_TAG).assertIsDisplayed()
        compose.onNodeWithTag("linked_devices.device.tablet").assertIsDisplayed()
    }

    @Test fun retryIsDisabledWhileReading() {
        content(LinkedDeviceRosterState(readFailed = true, refreshing = true))
        compose.onNodeWithTag(LINKED_DEVICES_RETRY_TAG).assertIsNotEnabled()
    }

    /** All devices are listed in one clean Your devices group with compact 2-line subtitles. */
    @Test fun devicesAreGroupedUnderYourDevices() {
        content(fixtureRosterState())
        compose.onNodeWithTag("linked_devices.group.devices").assertIsDisplayed()
        compose.onNodeWithTag("linked_devices.device.self").assertIsDisplayed()
        compose.onNodeWithTag("linked_devices.device.tablet").assertIsDisplayed()
        compose.onNodeWithTag("linked_devices.device.old").assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_EMPTY_TAG).assertDoesNotExist()
    }

    /** Completed and inconsistent inventories disappear. An outstanding inventory belongs to its exact slot. */
    @Test fun progressIsScopedToADeviceAndDisappearsWhenDone() {
        val self = fixtureDevice("self", isThisDevice = true)
        val sibling = fixtureDevice("sibling")
        val roster = LinkedDeviceRoster(self, listOf(sibling), emptyList())
        val progress = LinkChatProgressFfi("sibling", false, 12u, 5u)
        val active = roster.withChatProgress(listOf(progress))
        assertNull(active.thisDevice?.chatProgress)
        assertEquals(progress, active.device("sibling")?.chatProgress)
        assertNull(roster.withChatProgress(listOf(progress.copy(remaining = 0u))).device("sibling")?.chatProgress)
        assertNull(roster.withChatProgress(listOf(progress.copy(remaining = 13u))).device("sibling")?.chatProgress)
        content(LinkedDeviceRosterState(roster = active))
        val adding = context.getString(R.string.link_device_adding_chats, 7, 12)
        compose.onNodeWithText(adding, substring = true).assertExists()
    }

    @Test fun aRosterWithOnlyThisDeviceListsOnlyThisDevice() {
        val onlySelf = LinkedDeviceRoster(fixtureDevice("self", isThisDevice = true), emptyList(), emptyList())
        content(LinkedDeviceRosterState(roster = onlySelf))
        compose.onNodeWithTag("linked_devices.device.self").assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_EMPTY_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).assertIsNotEnabled()
    }

    /** A device without a name gets the fallback name rather than a blank title. */
    @Test fun anUnnamedDeviceUsesTheFallbackName() {
        content(fixtureRosterState())
        compose.onNodeWithText(context.getString(R.string.linked_devices_unnamed), substring = true).assertIsDisplayed()
    }

    /** A device says which device linked it, by name or as unnamed, and says nothing when MDK names no linker. */
    @Test fun theSummaryNamesTheLinkingDevice() {
        lateinit var named: List<String>
        lateinit var unnamed: List<String>
        lateinit var unknown: List<String>
        compose.setContent {
            named = linkedDeviceSummary(fixtureDevice("named", linkedByLabel = "Phone"))
            unnamed = linkedDeviceSummary(fixtureDevice("unnamed", linkedByLabel = ""))
            unknown = linkedDeviceSummary(fixtureDevice("unknown"))
        }
        val unnamedDevice = context.getString(R.string.linked_devices_unnamed)
        val prefix = context.getString(R.string.linked_devices_linked_by, "").trim()
        compose.runOnIdle {
            assertEquals(true, context.getString(R.string.linked_devices_linked_by, "Phone") in named)
            assertEquals(true, context.getString(R.string.linked_devices_linked_by, unnamedDevice) in unnamed)
            assertEquals(false, unknown.any { it.startsWith(prefix) })
        }
    }

    /** The hub row stays compact 2-line while the detail summary includes link history and client. */
    @Test fun theRosterLeavesLinkHistoryToTheDevicePage() {
        lateinit var rowSubtitle: String
        lateinit var page: List<String>
        val device = fixtureDevice("named", linkedByLabel = "Phone", lastActiveAtSeconds = FIXTURE_LINKED_AT)
        compose.setContent {
            rowSubtitle = linkedDeviceRowSubtitle(device)
            page = linkedDeviceSummary(device)
        }
        val linkedBy = context.getString(R.string.linked_devices_linked_by, "Phone")
        val linkedOnPrefix = context.getString(R.string.linked_devices_linked_on, "").trim()
        val activePrefix = context.getString(R.string.linked_devices_active_on, "").trim()
        compose.runOnIdle {
            assertEquals(true, page.any { it.startsWith(linkedOnPrefix) && "2026" in it })
            assertEquals(true, linkedBy in page)
            assertEquals(true, page.any { it.startsWith(activePrefix) })
            assertEquals(false, linkedOnPrefix in rowSubtitle)
            assertEquals(true, rowSubtitle.startsWith(activePrefix))
        }
    }

    /** A device is drawn as a handheld one, an unnamed platform included, unless its platform names a computer. */
    @Test fun aDeviceGetsTheGlyphOfItsPlatform() {
        assertEquals(R.drawable.ic_device, linkedDeviceIcon(""))
        assertEquals(R.drawable.ic_device, linkedDeviceIcon("Android"))
        assertEquals(R.drawable.ic_device, linkedDeviceIcon("watch"))
        assertEquals(R.drawable.ic_device_laptop, linkedDeviceIcon(" macOS "))
        assertEquals(R.drawable.ic_device_desktop, linkedDeviceIcon("LINUX"))
        assertEquals(R.drawable.ic_device_desktop, linkedDeviceIcon("Windows"))
    }

    /** Hub row subtitles drop "No activity seen yet" and format This device, Active, Inactive, and Removal cleanly. */
    @Test fun heartbeatLinesFollowWhatMdkObserved() {
        lateinit var selfRow: String
        lateinit var silentRow: String
        lateinit var seenRow: String
        lateinit var inactiveRow: String
        lateinit var removingRow: String
        lateinit var selfDetail: List<String>
        compose.setContent {
            selfRow = linkedDeviceRowSubtitle(fixtureDevice("self", isThisDevice = true))
            silentRow = linkedDeviceRowSubtitle(fixtureDevice("silent"))
            seenRow = linkedDeviceRowSubtitle(fixtureDevice("seen", lastActiveAtSeconds = FIXTURE_LINKED_AT))
            inactiveRow =
                linkedDeviceRowSubtitle(
                    fixtureDevice("inactive", platform = "Linux", status = LinkedDeviceStatusFfi.INACTIVE),
                )
            removingRow = linkedDeviceRowSubtitle(fixtureDevice("rem", removalPending = true))
            selfDetail = linkedDeviceSummary(fixtureDevice("self", isThisDevice = true))
        }
        val activePrefix = context.getString(R.string.linked_devices_active_on, "").trim()
        compose.runOnIdle {
            assertEquals("This device · Android", selfRow)
            assertEquals("Android", silentRow)
            assertEquals(true, seenRow.startsWith(activePrefix))
            assertEquals("Inactive", inactiveRow)
            assertEquals("Removal in progress", removingRow)
            assertEquals(false, selfDetail.any { it.startsWith(activePrefix) })
            assertEquals("White Noise", selfDetail.first())
        }
    }

    /** The state line reports a pending removal first, then the roster's status, then local inactivity. */
    @Test fun theStateLineFollowsMdksPrecedence() {
        assertNull(linkedDeviceStateLabel(fixtureDevice("a")))
        assertEquals(
            R.string.linked_devices_removal_pending,
            linkedDeviceStateLabel(fixtureDevice("a", status = LinkedDeviceStatusFfi.LEAVING, removalPending = true)),
        )
        assertEquals(
            R.string.linked_devices_status_inactive,
            linkedDeviceStateLabel(fixtureDevice("a", status = LinkedDeviceStatusFfi.INACTIVE, inactive = true)),
        )
        assertEquals(
            R.string.linked_devices_status_leaving,
            linkedDeviceStateLabel(fixtureDevice("a", status = LinkedDeviceStatusFfi.LEAVING)),
        )
        assertEquals(
            R.string.linked_devices_status_moved,
            linkedDeviceStateLabel(fixtureDevice("a", status = LinkedDeviceStatusFfi.MOVED)),
        )
        assertEquals(
            R.string.linked_devices_judged_inactive,
            linkedDeviceStateLabel(fixtureDevice("a", inactive = true)),
        )
    }

    /** The Account hub has no Devices row unless the caller supplies one. */
    @Test fun theAccountHubOmitsLinkedDevicesByDefault() {
        compose.setContent { WhiteNoiseTheme { AccountHubGroup(ProfileReadiness.Loading) {} } }
        compose.onNodeWithTag("settings.account.linked_devices").assertDoesNotExist()
    }

    @Test fun theAccountHubRowOpensLinkedDevicesWhenSupplied() {
        var opened = 0
        compose.setContent {
            WhiteNoiseTheme { AccountHubGroup(ProfileReadiness.Loading, onOpenLinkedDevices = { opened++ }) {} }
        }
        compose.onNodeWithTag("settings.account.linked_devices").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    /** SignInReviewPage shows Checking… and disables Check for sign-ins before the initial read finishes. */
    @Test fun signInReviewPageShowsCheckingAndDisablesCheckWhileUnloaded() {
        compose.setContent {
            WhiteNoiseTheme {
                SignInReviewPage(
                    state = SignInReviewState(list = SignInListState(loaded = false)),
                    actions = SignInReviewActions(),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.sign_ins_status_checking)).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).assertIsNotEnabled()
    }

    /** Requesting sign-in review on SignInAlerts while LinkedDevicesPages is composed pushes SignInReviewPage. */
    @Test fun pendingSignInReviewEntryPushesSignInReviewWhileRouteIsComposed() {
        val account = "personal"
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = account,
            )
        app.signInAlerts.clearSignInReview()
        val controller = DeviceLinkController(account, inertProxy(DeviceLinkNative::class.java))
        val management =
            DeviceManagement(
                LinkedDeviceManagementController(account, inertProxy(LinkedDeviceManagementNative::class.java)),
                SignInReviewController(account, inertProxy(SignInReviewNative::class.java)),
            )
        compose.setContent {
            WhiteNoiseTheme {
                LinkedDevicesPages(app, controller, management, onBack = {}, onOpenChat = null)
            }
        }
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertDoesNotExist()
        // A request for a different runtime generation must not hijack this route.
        app.signInAlerts.requestSignInReview(account, app.runtimeGeneration + 1)
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertDoesNotExist()
        // A matching live request pushes SignInReviewPage and consumes itself.
        app.signInAlerts.requestSignInReview(account, app.runtimeGeneration)
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.sign_ins_status_checking)).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).assertIsNotEnabled()
        assertNull(app.signInAlerts.signInReviewRequest)
    }

    /** Switching dialogScopeKey (account/runtime) closes open hub dialogs so they never leak across profiles. */
    @Test fun compromiseDialogResetsWhenDialogScopeKeyChanges() {
        val scopeKey = mutableStateOf("account-a" to 1)
        val warning = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot", null, 1u)
        compose.setContent {
            WhiteNoiseTheme {
                LinkedDevicesContent(
                    fixtureRosterState(),
                    onBack = {},
                    health = LinkedDevicesHealth(review = SignInReviewState(warning = listOf(warning))),
                    dialogScopeKey = scopeKey.value,
                )
            }
        }
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).performClick()
        compose.onNodeWithText(context.getString(R.string.compromise_dialog_title)).assertIsDisplayed()
        scopeKey.value = "account-b" to 1
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.compromise_dialog_title)).assertDoesNotExist()
    }

    /** A failed first local sign-in read keeps Check enabled on SignInReviewPage and recovers in place. */
    @Test fun failedInitialSignInReadEnablesRetryOnSignInReviewPageAndRecovers() {
        val account = "personal"
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { "aa".repeat(32) },
                accounts = listOf(UiOtherFixtures.account(account, "aa".repeat(32))),
                activeAccountRef = account,
            )
        app.signInAlerts.clearSignInReview()
        val recovered =
            UnrecognizedSignInFfi(
                slotIdHex = "slot-recovered",
                client = "White Noise Linux",
                appearedAt = 1u,
                lastSeenAt = 2u,
                beforeThisDevice = false,
                signedIn = true,
                state = UnrecognizedSignInStateFfi.PROMPT,
                linkedBySlotIdHex = null,
                previouslyLinkedHere = false,
                otherPqKey = false,
            )
        val signInNative =
            object : SignInReviewNative {
                override suspend fun unrecognizedSignIns(accountRef: String) = throw TransportClosed()

                override suspend fun checkSignIns(accountRef: String): List<UnrecognizedSignInFfi> = listOf(recovered)

                override suspend fun answerSignIn(
                    accountRef: String,
                    slotIdHex: String,
                    response: SignInResponseFfi,
                ) = Unit

                override suspend fun compromiseWarning(accountRef: String): List<CompromiseWarningItemFfi> = emptyList()

                override suspend fun dismissCompromiseWarning(accountRef: String) = Unit

                override suspend fun startedFresh(accountRef: String): Boolean = false

                override suspend fun startFresh(accountRef: String) = Unit
            }
        val controller = DeviceLinkController(account, inertProxy(DeviceLinkNative::class.java))
        val signIns = SignInReviewController(account, signInNative)
        runBlocking { signIns.refresh() }
        val management =
            DeviceManagement(
                LinkedDeviceManagementController(account, inertProxy(LinkedDeviceManagementNative::class.java)),
                signIns,
            )
        app.signInAlerts.requestSignInReview(account, app.runtimeGeneration)
        compose.setContent {
            WhiteNoiseTheme {
                LinkedDevicesPages(app, controller, management, onBack = {}, onOpenChat = null)
            }
        }
        compose.onNodeWithTag(SIGN_INS_PAGE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertDoesNotExist()
        compose.onNodeWithTag("sign_ins.row.slot-recovered").assertIsDisplayed()
        compose.onNodeWithText("White Noise Linux", substring = true).assertIsDisplayed()
    }

    /** A failed check scrolls the newly inserted error callout into view on both first and repeat failures. */
    @Test fun failedCheckScrollsErrorCalloutIntoViewOnScrollableSignInList() {
        val rows =
            List(8) { index ->
                UnrecognizedSignInFfi(
                    slotIdHex = "slot-$index",
                    client = "White Noise $index",
                    appearedAt = 1u,
                    lastSeenAt = 2u,
                    beforeThisDevice = false,
                    signedIn = true,
                    state = UnrecognizedSignInStateFfi.PROMPT,
                    linkedBySlotIdHex = null,
                    previouslyLinkedHere = false,
                    otherPqKey = false,
                )
            }
        val state = mutableStateOf(SignInReviewState(list = SignInListState(signIns = rows, loaded = true)))
        compose.setContent {
            WhiteNoiseTheme { SignInReviewPage(state.value, SignInReviewActions(), onBack = {}) }
        }
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertDoesNotExist()

        // First failure inserts sign-ins.check-failed above sign-ins.rows; list must scroll to reveal it.
        state.value = state.value.copy(list = state.value.list.copy(checking = true))
        compose.waitForIdle()
        state.value = state.value.copy(list = state.value.list.copy(checking = false, checkFailed = true))
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertIsDisplayed()

        // Repeat failure after scrolling down must also bring the error callout back into view.
        compose.onNodeWithTag("sign_ins.row.slot-7").performScrollTo().assertIsDisplayed()
        state.value = state.value.copy(list = state.value.list.copy(checking = true))
        compose.waitForIdle()
        state.value = state.value.copy(list = state.value.list.copy(checking = false, checkFailed = true))
        compose.waitForIdle()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertIsDisplayed()
    }

    /** Pending removal takes precedence over stale chat-link progress on a hub device row. */
    @Test fun hubRowPrioritizesRemovalInProgressOverChatProgress() {
        val removingWithProgress =
            fixtureDevice(
                slot = "slot-removing",
                label = "Old laptop",
                platform = "Linux",
                removalPending = true,
            ).copy(chatProgress = LinkChatProgressFfi("slot-removing", false, 3u, 2u))
        content(
            LinkedDeviceRosterState(
                roster =
                    LinkedDeviceRoster(
                        thisDevice = fixtureDevice("self", isThisDevice = true),
                        others = emptyList(),
                        removing = listOf(removingWithProgress),
                    ),
            ),
        )
        compose.onNodeWithText("Old laptop").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.linked_devices_removal_pending)).assertIsDisplayed()
        compose.onNodeWithText("1 of 3", substring = true).assertDoesNotExist()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> inertProxy(type: Class<T>): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            error("Unexpected call: ${method.name}")
        } as T

    /** Renders the roster screen for [state]. */
    private fun content(
        state: LinkedDeviceRosterState,
        onRetry: () -> Unit = {},
    ) {
        val actions = LinkedDevicesActions(onRetry = onRetry)
        compose.setContent { WhiteNoiseTheme { LinkedDevicesContent(state, onBack = {}, actions = actions) } }
    }
}
