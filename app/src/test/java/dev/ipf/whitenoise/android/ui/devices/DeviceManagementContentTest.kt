package dev.ipf.whitenoise.android.ui.devices

import android.Manifest
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.LinkedDeviceAction
import dev.ipf.whitenoise.android.state.LinkedDeviceActionFailure
import dev.ipf.whitenoise.android.state.LinkedDeviceChatCounts
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRow
import dev.ipf.whitenoise.android.state.LinkedDeviceSettingsPatch
import dev.ipf.whitenoise.android.state.SignInListState
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Instant

/** Managing devices and reviewing sign-ins sends exactly what the user chose and keeps distinct actions distinct. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class DeviceManagementContentTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A device's page is headed by its compact single-line metadata header and explains it on long-press. */
    @Test fun theDevicePageIsHeadedByItsFactsAndExplainsThem() {
        val device = fixtureDevice("tablet", label = "Tablet", linkedByLabel = "Phone")
        compose.setContent { WhiteNoiseTheme { ExplanationHost { LinkedDeviceDetailContent(device, false, {}) } } }
        val linkedBy = context.getString(R.string.linked_devices_linked_by, "Phone")
        compose.onAllNodes(hasText("Tablet")).assertCountEquals(2)
        compose
            .onNodeWithTag(DEVICE_DETAIL_HERO_TAG)
            .assertIsDisplayed()
            .assertTextContains("White Noise · Android", substring = true)
            .assertTextContains(linkedBy, substring = true)
            .performTouchInput { longClick() }
        val explanation = context.getString(R.string.explanation_linked_device_row)
        compose.onNodeWithTag("explanation.body").assertTextEquals(explanation)
    }

    /** A long device name stays readable on Rename and shows compact metadata below the top bar. */
    @Test fun aLongNameIsShownInTheTopBarWithCompactMetadataBelow() {
        val name = "Workshop bench computer by the north window ".padEnd(64, 'x')
        detail(fixtureDevice("tablet", label = name))
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).assertIsDisplayed().assertTextContains(name, substring = true)
        compose
            .onNodeWithTag(DEVICE_DETAIL_HERO_TAG)
            .assertIsDisplayed()
            .assertTextContains("White Noise · Android", substring = true)
    }

    /** Long-pressing Keep while inactive reveals the full removal and sign-out explanation. */
    @Test fun keepWhileInactiveLongPressShowsFullExplanation() {
        val device = fixtureDevice("tablet", label = "Tablet")
        compose.setContent { WhiteNoiseTheme { ExplanationHost { LinkedDeviceDetailContent(device, false, {}) } } }
        compose.onNodeWithTag(DEVICE_DETAIL_KEEP_TAG).performTouchInput { longClick() }
        val explanation = context.getString(R.string.device_detail_keep_explanation)
        compose.onNodeWithTag("explanation.body").assertTextEquals(explanation)
    }

    /** Each switch sends a patch that names only its own setting. */
    @Test fun eachSwitchPatchesOnlyItsOwnSetting() {
        val patches = mutableListOf<LinkedDeviceSettingsPatch>()
        detail(fixtureDevice("tablet", label = "Tablet"), LinkedDeviceDetailActions(onSettings = { patches += it }))
        compose.onNodeWithTag(DEVICE_DETAIL_ADD_TO_CHATS_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_BRING_HISTORY_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_KEEP_TAG).performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    LinkedDeviceSettingsPatch(addToAllChats = false),
                    LinkedDeviceSettingsPatch(bringHistory = true),
                    LinkedDeviceSettingsPatch(keepWhileInactive = true),
                ),
                patches,
            )
        }
    }

    /** Renaming saves the trimmed name; an empty name is allowed because it clears the name. */
    @Test fun renamingSavesTheTrimmedName() {
        val names = mutableListOf<String>()
        detail(fixtureDevice("tablet", label = "Tablet"), LinkedDeviceDetailActions(onRename = { names += it }))
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_FIELD_TAG).performTextReplacement("  Desk  ")
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_SAVE_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_FIELD_TAG).performTextReplacement("")
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_SAVE_TAG).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("Desk", ""), names) }
    }

    /** A name over MDK's byte limit says so and cannot be saved. */
    @Test fun anOverlongNameCannotBeSaved() {
        var renames = 0
        detail(fixtureDevice("tablet"), LinkedDeviceDetailActions(onRename = { renames++ }))
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_FIELD_TAG).performTextReplacement("é".repeat(33))
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_SAVE_TAG).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.link_request_label_too_long)).assertExists()
        compose.runOnIdle { assertEquals(0, renames) }
    }

    /** Removal needs a second, explicit confirmation; cancelling it removes nothing. */
    @Test fun removalNeedsConfirmation() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        var removals = 0
        detail(fixtureDevice("tablet", label = "Tablet"), LinkedDeviceDetailActions(onRemove = { removals++ }))
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, removals) }
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0, removals) }
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
        compose.runOnIdle { assertEquals(1, removals) }
    }

    /** The persistent refusal exposes its full advice to accessibility and closes only on dismissal. */
    @Test fun pendingRemovalAdviceAnnouncesItsRecoveryAndCanBeDismissed() {
        val open = mutableStateOf(false)
        val advice = listOf(AppText.Resource(R.string.device_link_pending_approver_named, listOf("Laptop")))
        compose.setUiOtherContent {
            if (open.value) PendingDeviceRemovalDialog(advice, onDismiss = { open.value = false })
        }
        compose.runOnIdle { open.value = true }
        compose
            .onNodeWithText(advice.single().resolve(context))
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText(context.getString(R.string.ok)).performClick()
        compose.onNodeWithText(context.getString(R.string.device_action_link_pending)).assertDoesNotExist()
    }

    /** A refused removal opens recoverable guidance without pointing to an approver that is being removed. */
    @Test fun removalRefusalWithAnApproverBeingRemovedShowsOnlyTheFallback() {
        val account = "personal"
        val approver = fixtureDevice("laptop", label = "Laptop", removalPending = true)
        val target =
            fixtureDevice("tablet", label = "Tablet").copy(
                linkedBySlotIdHex = approver.slotIdHex,
                linkedAtSeconds = Instant.now().epochSecond,
            )
        val roster = LinkedDeviceRoster(thisDevice = null, others = listOf(target), removing = listOf(approver))
        val unexpectedNative =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                error("Unexpected native method: ${method.name}")
            } as MarmotInterface
        val native =
            object : MarmotInterface by unexpectedNative {
                override suspend fun removeLinkedDevice(
                    accountRef: String,
                    slotIdHex: String,
                ) {
                    assertEquals(account, accountRef)
                    assertEquals(target.slotIdHex, slotIdHex)
                    throw MarmotKitException.Runtime("device group refused: device_link_pending")
                }
            }
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
                initialMarmotRuntime = AppMarmotRuntime("test", native),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val management =
            DeviceManagement(
                LinkedDeviceManagementController(account, RuntimeLinkedDeviceManagement(state)),
                SignInReviewController(account, RuntimeSignInReview(state)),
            )
        compose.setUiOtherContent { DeviceManagementFailureEffect(state, management, roster) }
        compose.runOnIdle { runBlocking { management.devices.remove(target.slotIdHex) } }

        compose.onNodeWithText(context.getString(R.string.device_action_link_pending)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(
                LinkedDeviceActionFailure.LinkPending(LinkedDeviceAction.Remove, target.slotIdHex),
                management.devices.failure,
            )
            assertNull(state.toast)
        }
        // The Devices list still shows this approver as being removed, so the dialog may not call it merely unknown.
        compose.onNodeWithText("unknown or being removed", substring = true).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_link_pending_approver_unknown)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ok)).performClick()
        compose.onNodeWithText(context.getString(R.string.device_action_link_pending)).assertDoesNotExist()
        compose.runOnIdle { assertNull(management.devices.failure) }
    }

    /** This device cannot be removed from its own page; signing out is how it leaves. */
    @Test fun thisDeviceHasNoRemoveAction() {
        detail(fixtureDevice("self", label = "Pixel", isThisDevice = true))
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).assertIsEnabled()
    }

    /** A device whose removal is pending says so and cannot be edited or removed again. */
    @Test fun aDeviceBeingRemovedCannotBeEdited() {
        detail(fixtureDevice("old", label = "Old phone", removalPending = true))
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_DETAIL_KEEP_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).assertDoesNotExist()
    }

    /** While an edit runs every control is disabled, so a second tap sends nothing. */
    @Test fun controlsAreDisabledWhileAnEditRuns() {
        detail(fixtureDevice("tablet"), busy = true)
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_DETAIL_ADD_TO_CHATS_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().assertIsNotEnabled()
    }

    /** Tapping a roster row asks to open that device. */
    @Test fun aRosterRowOpensItsDevice() {
        val opened = mutableListOf<String>()
        roster(actions = LinkedDevicesActions(onOpenDevice = { opened += it }))
        compose.onNodeWithTag("linked_devices.device.tablet").performClick()
        compose.runOnIdle { assertEquals(listOf("tablet"), opened) }
    }

    /** A chat count is shown only when MDK reported one above zero; unknown and zero show nothing. */
    @Test fun chatCountsShowOnlyAboveZero() {
        val counts = LinkedDeviceChatCounts(closedToLinkedDevices = 3, holdingRemovedDevice = 0)
        roster(LinkedDevicesHealth(counts = counts))
        compose.onNodeWithText(context.getString(R.string.devices_chats_not_on_linked)).assertExists()
        compose
            .onNodeWithText(context.resources.getQuantityString(R.plurals.devices_count_to_check, 3, 3))
            .assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG).assertDoesNotExist()
    }

    /** A removed device still in chats is elevated to a top amber alert strip whose tap explains admin removal. */
    @Test fun leftoverRemovedDeviceChatsAppearAsTopAlertStrip() {
        val counts = LinkedDeviceChatCounts(holdingRemovedDevice = 2)
        roster(LinkedDevicesHealth(counts = counts))
        compose.onNodeWithTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG).assertIsDisplayed().performClick()
        compose.onNodeWithText(context.getString(R.string.devices_leftover_chats_detail)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ok)).performClick()
        compose.onNodeWithText(context.getString(R.string.devices_leftover_chats_detail)).assertDoesNotExist()
    }

    /** With no counts read, no count row is shown. */
    @Test fun unknownChatCountsShowNothing() {
        roster(LinkedDevicesHealth())
        compose.onNodeWithTag(LINKED_DEVICES_CLOSED_CHATS_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG).assertDoesNotExist()
    }

    /** A stalled device shows a top repair alert strip, and an overdue refresh is a separate informational strip. */
    @Test fun aStalledDeviceAndAnOverdueRefreshAreSeparateNotices() {
        var repairs = 0
        roster(
            LinkedDevicesHealth(stalled = true, keyPackageRefreshOverdue = true),
            LinkedDevicesActions(onRepair = { repairs++ }),
        )
        compose.onNodeWithTag(LINKED_DEVICES_STALLED_TAG).assertExists().performClick()
        compose.onNodeWithTag(LINKED_DEVICES_OVERDUE_TAG).assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_TAG).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, repairs) }
    }

    /** A lost repair reply keeps its explicit in-screen repair strip reachable even on a healthy group. */
    @Test fun anUncertainDiscardKeepsRepairReachable() {
        var repairs = 0
        roster(LinkedDevicesHealth(repairNeedsConfirmation = true), LinkedDevicesActions(onRepair = { repairs++ }))
        compose.onNodeWithText(context.getString(R.string.device_repair_confirm_in_screen)).assertIsDisplayed()
        compose.onNodeWithTag(LINKED_DEVICES_STALLED_TAG).performClick()
        compose.runOnIdle { assertEquals(1, repairs) }
    }

    /** A healthy group gets no alert, but a user can still deliberately start a repair under Advanced. */
    @Test fun aHealthyDeviceShowsNoNotice() {
        var repairs = 0
        roster(LinkedDevicesHealth(), LinkedDevicesActions(onRepair = { repairs++ }))
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, repairs) }
        compose.onNodeWithTag(LINKED_DEVICES_STALLED_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_OVERDUE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).assertDoesNotExist()
    }

    /** The repair explains itself and happens only on its own confirmation. */
    @Test fun repairHappensOnlyAfterItsExplanation() {
        var repairs = 0
        var dismissals = 0
        val open = mutableStateOf(true)
        compose.setUiOtherContent {
            if (open.value) RepairDeviceLinkDialog(onRepair = { repairs++ }, onDismiss = { dismissals++ })
        }
        compose.onNodeWithText(context.getString(R.string.devices_repair_confirm)).assertExists()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0 to 1, repairs to dismissals) }
        // Cancel closes the dialog, so the question is asked again before confirming.
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_CONFIRM_TAG).performClick()
        compose.runOnIdle { assertEquals(1, repairs) }
    }

    /** The compromise alert strip opens Protect your account with the 3 steps, disclaimer, and Keep/Hide choices. */
    @Test fun theWarningCanOnlyBeHiddenHere() {
        var dismissals = 0
        val warning = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot", null, 1u)
        roster(
            LinkedDevicesHealth(review = SignInReviewState(warning = listOf(warning))),
            LinkedDevicesActions(review = SignInReviewActions(onDismissWarning = { dismissals++ })),
        )
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.compromise_strip_title)).assertIsDisplayed()
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).performClick()
        compose.onNodeWithText(context.getString(R.string.compromise_dialog_title)).assertIsDisplayed()
        compose
            .onNodeWithText(context.getString(R.string.compromise_warning_step_move), substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.compromise_dialog_hide_disclaimer)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.compromise_dialog_keep)).performClick()
        compose.runOnIdle { assertEquals(0, dismissals) }
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).performClick()
        compose.onNodeWithTag(COMPROMISE_WARNING_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test fun eachWarningReasonHasItsOwnSentence() {
        val texts = CompromiseWarningReasonFfi.entries.map(::compromiseWarningText)
        assertEquals(CompromiseWarningReasonFfi.entries.size, texts.toSet().size)
    }

    /** Sign-ins status row distinguishes unloaded, none, pending-only count, and failures. */
    @Test fun signInStatusRowReportsAllStatesAccurately() {
        lateinit var unloaded: String
        lateinit var none: String
        lateinit var countOnly: String
        lateinit var answeredExcluded: String
        lateinit var failedEmpty: String
        lateinit var failedWithCached: String
        val settled = signIn("d").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE)
        val mine = signIn("c").copy(state = UnrecognizedSignInStateFfi.NOT_NOW)
        compose.setContent {
            unloaded = signInReviewStatusSummary(SignInListState())
            none = signInReviewStatusSummary(SignInListState(emptyList(), loaded = true, checkFailed = false))
            countOnly =
                signInReviewStatusSummary(SignInListState(listOf(signIn("a")), loaded = true, checkFailed = false))
            answeredExcluded =
                signInReviewStatusSummary(
                    SignInListState(listOf(signIn("a"), mine, settled), loaded = true, checkFailed = false),
                    mine = setOf("c"),
                )
            failedEmpty = signInReviewStatusSummary(SignInListState(emptyList(), loaded = true, checkFailed = true))
            failedWithCached =
                signInReviewStatusSummary(SignInListState(listOf(signIn("a")), loaded = true, checkFailed = true))
        }
        compose.runOnIdle {
            assertEquals("Checking…", unloaded)
            assertEquals("None found", none)
            assertEquals("1 to review", countOnly)
            assertEquals("1 to review", answeredExcluded)
            assertEquals("Couldn’t check · Retry", failedEmpty)
            assertEquals("1 to review · Couldn’t refresh", failedWithCached)
        }
    }

    /** A failed check is announced above the sign-ins already listed inside the review sheet; it never empties it. */
    @Test fun aFailedCheckKeepsTheListedSignIns() {
        val list = SignInListState(signIns = listOf(signIn("a")), loaded = true, checkFailed = true)
        roster(LinkedDevicesHealth(review = SignInReviewState(list = list)))
        compose.onNodeWithText("1 to review · Couldn’t refresh").assertIsDisplayed()
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).performClick()
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).assertExists()
        compose.onNodeWithTag("sign_ins.row.a").assertExists()
    }

    /** A fresh start is offered only for unanswered sign-ins from before this device, and not after one was taken. */
    @Test fun aFreshStartIsOfferedOnlyWhenItApplies() {
        val before = signIn("a", beforeThisDevice = true)

        fun state(
            signIns: List<UnrecognizedSignInFfi>,
            startedFresh: Boolean = false,
        ) = SignInReviewState(SignInListState(signIns, loaded = true), startedFresh = startedFresh)
        assertTrue(offersStartFresh(state(listOf(before))))
        assertFalse(offersStartFresh(state(listOf(signIn("b")))))
        assertFalse(offersStartFresh(state(listOf(before.copy(state = UnrecognizedSignInStateFfi.NOT_NOW)))))
        assertFalse(offersStartFresh(state(listOf(before), startedFresh = true)))
        assertFalse(offersStartFresh(state(emptyList())))
    }

    /** A new sign-in asks one yes or no question in its row. Checking for more is separate and answers nothing. */
    @Test fun aNewSignInAsksYesOrNoInItsRow() {
        val sent = signIns(signIn("a"))
        compose.onNodeWithText(context.getString(R.string.sign_in_question_new)).performScrollTo().assertExists()
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("check"), sent) }
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("check", "mine a", "reject a"), sent) }
    }

    /** A sign-in from before this device asks the same way, with a question about a device the user already had. */
    @Test fun aSignInFromBeforeThisDeviceAsksWhetherItIsTheirs() {
        signIns(signIn("a", beforeThisDevice = true).copy(previouslyLinkedHere = true))
        compose.onNodeWithText(context.getString(R.string.sign_in_question_before)).performScrollTo().assertExists()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).assertExists()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertExists()
        compose
            .onNodeWithText(context.getString(R.string.sign_in_previously_linked), substring = true)
            .assertExists()
    }

    /** A sign-in the user called theirs says how to link it. A tap asks again, and Yes then changes nothing. */
    @Test fun aSignInMarkedMineCanBeAnsweredAgain() {
        val sent = signIns(signIn("a").copy(state = UnrecognizedSignInStateFfi.NOT_NOW), mine = setOf("a"))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.sign_in_link_there), substring = true).assertExists()
        compose.onNodeWithTag("sign_ins.row.a").performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithTag("sign_ins.row.a").performScrollTo().performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("reject a"), sent) }
    }

    /** The app name is a claim by whoever signed in, so it is never a row's title. */
    @Test fun aRowClaimsTheAppAndNeverTitlesIt() {
        signIns(signIn("a"))
        val claim = context.getString(R.string.sign_in_claim, signInClientClaim("White Noise"))
        compose.onNodeWithText(claim, substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("White Noise").assertDoesNotExist()
    }

    /** A sign-in another device answered can only be cleared, which is not a rejection. */
    @Test fun aSignInAnsweredElsewhereCanOnlyBeCleared() {
        listOf(UnrecognizedSignInStateFfi.LINKED_ELSEWHERE, UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE).forEach {
            val settled = signIn("a").copy(state = it)
            assertEquals(SignInAnswerChoice.DismissOnly, signInAnswerChoice(settled, mine = true))
        }
        val sent = signIns(signIn("a").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("dismiss a"), sent) }
    }

    /** The contact warning shows only once the user has called the sign-in theirs, when they can act on it. */
    @Test fun onlyTheUsersOwnSignInMentionsTheContactWarning() {
        val other = signIn("a").copy(otherPqKey = true, state = UnrecognizedSignInStateFfi.NOT_NOW)
        signIns(other, signIn("b").copy(otherPqKey = true), mine = setOf("a"))
        val warning = hasText(context.getString(R.string.sign_in_other_key), substring = true)
        compose.onAllNodes(warning).assertCountEquals(1)
        compose.onNode(hasTestTag("sign_ins.row.a") and warning).assertExists()
    }

    /** A device that signed out can't be linked, so its row doesn't tell the user to link it. */
    @Test fun aSignedOutDeviceIsNotAskedToLink() {
        val gone = signIn("a").copy(otherPqKey = true, signedIn = false, state = UnrecognizedSignInStateFfi.NOT_NOW)
        signIns(gone, mine = setOf("a"))
        compose.onNodeWithText(context.getString(R.string.sign_in_signed_out), substring = true).assertExists()
        listOf(R.string.sign_in_other_key, R.string.sign_in_link_here, R.string.sign_in_link_there).forEach {
            compose.onNodeWithText(context.getString(it), substring = true).assertDoesNotExist()
        }
    }

    /** Renders one device's page. */
    private fun detail(
        device: LinkedDeviceRow,
        actions: LinkedDeviceDetailActions = LinkedDeviceDetailActions(),
        busy: Boolean = false,
    ) {
        compose.setContent { WhiteNoiseTheme { LinkedDeviceDetailContent(device, busy, {}, actions) } }
    }

    /** Renders the roster with [health] and [actions], mounting SignInReviewPage when the row is tapped. */
    private fun roster(
        health: LinkedDevicesHealth = LinkedDevicesHealth(),
        actions: LinkedDevicesActions = LinkedDevicesActions(),
    ) {
        val showSignIns = mutableStateOf(false)
        compose.setContent {
            val state = fixtureRosterState()
            WhiteNoiseTheme {
                if (showSignIns.value) {
                    SignInReviewPage(health.review, actions.review) { showSignIns.value = false }
                } else {
                    LinkedDevicesContent(
                        state,
                        onBack = {},
                        actions = actions,
                        health = health,
                        onOpenSignInReview = { showSignIns.value = true },
                    )
                }
            }
        }
    }

    /** Renders the roster with [signIns], opens the Sign-ins review sheet, and returns what its rows ask for. */
    private fun signIns(
        vararg signIns: UnrecognizedSignInFfi,
        mine: Set<String> = emptySet(),
    ): List<String> {
        val sent = mutableListOf<String>()
        val list = SignInListState(signIns = signIns.toList(), loaded = true)
        roster(
            LinkedDevicesHealth(review = SignInReviewState(list = list, mine = mine)),
            LinkedDevicesActions(
                review =
                    SignInReviewActions(
                        onCheck = { sent += "check" },
                        onMine = { sent += "mine ${it.slotIdHex}" },
                        onReject = { sent += "reject ${it.slotIdHex}" },
                        onDismiss = { sent += "dismiss ${it.slotIdHex}" },
                    ),
            ),
        )
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).performClick()
        return sent
    }
}
