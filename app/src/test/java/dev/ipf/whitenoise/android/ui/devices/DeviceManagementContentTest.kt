package dev.ipf.whitenoise.android.ui.devices

import android.Manifest
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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
import dev.ipf.marmotkit.SignInResponseFfi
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

    /** A device's page is headed by its name and the facts MDK reports, link history included, read as one item. */
    @Test fun theDevicePageIsHeadedByItsFactsAndExplainsThem() {
        val device = fixtureDevice("tablet", label = "Tablet", linkedByLabel = "Phone")
        compose.setContent { WhiteNoiseTheme { ExplanationHost { LinkedDeviceDetailContent(device, false, {}) } } }
        val linkedBy = context.getString(R.string.linked_devices_linked_by, "Phone")
        compose
            .onNodeWithTag(DEVICE_DETAIL_HERO_TAG)
            .assertIsDisplayed()
            .assertTextContains("Tablet")
            .assertTextContains("White Noise · Android", substring = true)
            .assertTextContains(linkedBy, substring = true)
            .performTouchInput { longClick() }
        val explanation = context.getString(R.string.explanation_linked_device_row)
        compose.onNodeWithTag("explanation.body").assertTextEquals(explanation)
    }

    /** A name of the longest length a device can have is given in full in the header, whatever the title bar fits. */
    @Test fun aLongNameIsGivenInFullInTheHeader() {
        val name = "Workshop bench computer by the north window ".padEnd(64, 'x')
        detail(fixtureDevice("tablet", label = name))
        compose.onNodeWithTag(DEVICE_DETAIL_HERO_TAG).assertIsDisplayed().assertTextContains(name)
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
        compose.onNodeWithText(context.getString(R.string.devices_closed_chats, 3)).assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG).assertDoesNotExist()
    }

    /** With no counts read, no count row is shown. */
    @Test fun unknownChatCountsShowNothing() {
        roster(LinkedDevicesHealth())
        compose.onNodeWithTag(LINKED_DEVICES_CLOSED_CHATS_TAG).assertDoesNotExist()
        compose.onNodeWithTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG).assertDoesNotExist()
    }

    /** A stalled device is offered the repair, and an overdue refresh is a separate notice with no action. */
    @Test fun aStalledDeviceAndAnOverdueRefreshAreSeparateNotices() {
        var repairs = 0
        roster(
            LinkedDevicesHealth(stalled = true, keyPackageRefreshOverdue = true),
            LinkedDevicesActions(onRepair = { repairs++ }),
        )
        compose.onNodeWithTag(LINKED_DEVICES_STALLED_TAG).assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_OVERDUE_TAG).assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_TAG).performClick()
        compose.runOnIdle { assertEquals(1, repairs) }
    }

    /** A lost repair reply keeps its explicit repair action reachable even after MDK reports a healthy group. */
    @Test fun anUncertainDiscardKeepsRepairReachable() {
        var repairs = 0
        roster(LinkedDevicesHealth(repairNeedsConfirmation = true), LinkedDevicesActions(onRepair = { repairs++ }))
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_TAG).performClick()
        compose.runOnIdle { assertEquals(1, repairs) }
    }

    /** A healthy group gets no alert, but a user can still deliberately start a repair. */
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

    /** The warning says what to do and offers only Hide on this device, described as hiding it here only. */
    @Test fun theWarningCanOnlyBeHiddenHere() {
        var dismissals = 0
        val warning = CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "slot", null, 1u)
        roster(
            LinkedDevicesHealth(review = SignInReviewState(warning = listOf(warning))),
            LinkedDevicesActions(review = SignInReviewActions(onDismissWarning = { dismissals++ })),
        )
        compose.onNodeWithTag(COMPROMISE_WARNING_TAG).assertExists()
        compose.onNodeWithText(context.getString(R.string.compromise_warning_title)).assertExists()
        compose
            .onNodeWithText(context.getString(R.string.compromise_warning_step_move), substring = true)
            .assertExists()
        compose.onNodeWithText(context.getString(R.string.compromise_warning_dismiss)).assertExists()
        compose.onNodeWithText(context.getString(R.string.compromise_warning_dismiss_detail)).assertExists()
        compose.onNodeWithTag(COMPROMISE_WARNING_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test fun eachWarningReasonHasItsOwnSentence() {
        val texts = CompromiseWarningReasonFfi.entries.map(::compromiseWarningText)
        assertEquals(CompromiseWarningReasonFfi.entries.size, texts.toSet().size)
    }

    /** A failed check is announced above the sign-ins already listed; it never empties the list. */
    @Test fun aFailedCheckKeepsTheListedSignIns() {
        val list = SignInListState(signIns = listOf(signIn("a")), loaded = true, checkFailed = true)
        roster(LinkedDevicesHealth(review = SignInReviewState(list = list)))
        compose.onNodeWithTag(SIGN_INS_CHECK_FAILED_TAG).performScrollTo().assertExists()
        compose.onNodeWithTag("sign_ins.row.a").assertExists()
    }

    @Test fun checkingAndOpeningASignInAreSeparate() {
        var checks = 0
        val opened = mutableListOf<String>()
        val list = SignInListState(signIns = listOf(signIn("a")), loaded = true)
        roster(
            LinkedDevicesHealth(review = SignInReviewState(list = list)),
            LinkedDevicesActions(
                review = SignInReviewActions(onCheck = { checks++ }, onOpen = { opened += it.slotIdHex }),
            ),
        )
        compose.onNodeWithTag(SIGN_INS_CHECK_TAG).performScrollTo().performClick()
        compose.onNodeWithTag("sign_ins.row.a").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1 to listOf("a"), checks to opened) }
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

    /** A new sign-in offers Not now, Mine, don't link and This wasn't me, and each sends its own answer. */
    @Test fun aNewSignInOffersNotNowMineAndReject() {
        assertEquals(SignInAnswerChoice.NotNowOrReject, signInAnswerChoice(signIn("a")))
        var mine = 0
        val answers = review(signIn("a"), onMine = { mine++ })
        compose.onNodeWithText(context.getString(R.string.sign_in_question_new)).assertExists()
        compose.onNodeWithText(context.getString(R.string.sign_in_detail_new)).assertExists()
        compose.onNodeWithText(context.getString(R.string.sign_in_reject_confirm)).assertExists()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(SignInResponseFfi.NOT_NOW, SignInResponseFfi.REJECT), answers)
            assertEquals(1, mine)
        }
    }

    /** A sign-in already set aside is not offered Not now again, and one marked as the user's not Mine again. */
    @Test fun answersAlreadyGivenAreNotOfferedAgain() {
        review(signIn("a").copy(state = UnrecognizedSignInStateFfi.NOT_NOW), mine = true)
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_CLOSE_TAG).assertExists()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertExists()
        compose.onNodeWithText(context.getString(R.string.sign_in_mine_state)).assertExists()
    }

    /** A sign-in from before this device asks whether the user still has it and can be marked as not recognized. */
    @Test fun aSignInFromBeforeThisDeviceCanBeMarkedUnrecognized() {
        val before = signIn("a", beforeThisDevice = true)
        assertEquals(SignInAnswerChoice.NotNowOrDontRecognize, signInAnswerChoice(before))
        val answers = review(before)
        compose.onNodeWithText(context.getString(R.string.sign_in_question_before)).assertExists()
        compose.onNodeWithText(context.getString(R.string.sign_in_dont_recognize)).assertExists()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.NOT_NOW, SignInResponseFfi.REJECT), answers) }
    }

    /** A row leads with the time and shows the app name as a claim, never as its title. */
    @Test fun aRowLeadsWithTheTimeAndClaimsTheApp() {
        val list = SignInListState(signIns = listOf(signIn("a")), loaded = true)
        roster(LinkedDevicesHealth(review = SignInReviewState(list = list, mine = setOf("a"))))
        val claim = context.getString(R.string.sign_in_claim, signInClientClaim("White Noise"))
        compose.onNodeWithText(claim, substring = true).performScrollTo().assertExists()
        compose.onNodeWithText(context.getString(R.string.sign_in_mine_state), substring = true).assertExists()
        compose.onNode(hasTestTag("sign_ins.row.a") and hasText("White Noise")).assertDoesNotExist()
    }

    /** A sign-in another device answered can only be dismissed, which is not a rejection. */
    @Test fun aSignInAnsweredElsewhereCanOnlyBeDismissed() {
        listOf(UnrecognizedSignInStateFfi.LINKED_ELSEWHERE, UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE).forEach {
            assertEquals(SignInAnswerChoice.DismissOnly, signInAnswerChoice(signIn("a").copy(state = it)))
        }
        val answers = review(signIn("a").copy(state = UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_NOT_NOW_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.DISMISS), answers) }
    }

    @Test fun closingTheReviewAnswersNothing() {
        val answers = mutableListOf<SignInResponseFfi>()
        var closes = 0
        val before = signIn("a", beforeThisDevice = true)
        compose.setContent {
            WhiteNoiseTheme { SignInReviewDialog(before, onAnswer = { answers += it }, onClose = { closes++ }) }
        }
        compose.onNodeWithText(context.getString(R.string.close)).performClick()
        compose.runOnIdle { assertEquals(emptyList<SignInResponseFfi>() to 1, answers to closes) }
    }

    /** The affected sign-in alone gets a warning on the roster, including when set aside. */
    @Test fun onlyAnAffectedSignInShowsTheWarningOnTheRoster() {
        val other = signIn("a").copy(otherPqKey = true, state = UnrecognizedSignInStateFfi.NOT_NOW)
        val list = SignInListState(signIns = listOf(other, signIn("b")), loaded = true)
        roster(LinkedDevicesHealth(review = SignInReviewState(list = list)))
        val warning = hasText(context.getString(R.string.sign_in_other_key), substring = true)
        compose.onNode(hasTestTag("sign_ins.row.a") and warning).assertExists()
        compose.onNode(hasTestTag("sign_ins.row.b") and warning).assertDoesNotExist()
    }

    /** Recognition explains the direction of linking without answering the prompt or starting a reverse link. */
    @Test fun anotherKeyLeadsToLinkInstructions() {
        val answers = review(signIn("a").copy(otherPqKey = true))
        compose.onNodeWithText(context.getString(R.string.sign_in_other_key)).assertExists()
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).performClick()
        compose.onNodeWithText(context.getString(R.string.sign_in_link_instructions)).assertExists()
        compose.runOnIdle { assertTrue(answers.isEmpty()) }
    }

    /** A refusal has lasting consequences. Cancelling the second decision must leave the sign-in alone. */
    @Test fun rejectingAnotherKeyNeedsConfirmation() {
        val answers = review(signIn("a").copy(otherPqKey = true))
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithText(context.getString(R.string.sign_in_reject_warning)).assertExists()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertTrue(answers.isEmpty()) }
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.REJECT), answers) }
    }

    /** The missing-link note appears only when MDK reports that context. */
    @Test fun thePreviouslyLinkedNoteFollowsMdk() {
        review(signIn("a").copy(previouslyLinkedHere = true))
        compose.onNodeWithText(context.getString(R.string.sign_in_previously_linked)).assertExists()
    }

    /** Renders one device's page. */
    private fun detail(
        device: LinkedDeviceRow,
        actions: LinkedDeviceDetailActions = LinkedDeviceDetailActions(),
        busy: Boolean = false,
    ) {
        compose.setContent { WhiteNoiseTheme { LinkedDeviceDetailContent(device, busy, {}, actions) } }
    }

    /** Renders the roster with [health] and [actions]. */
    private fun roster(
        health: LinkedDevicesHealth = LinkedDevicesHealth(),
        actions: LinkedDevicesActions = LinkedDevicesActions(),
    ) {
        compose.setContent {
            val state = fixtureRosterState()
            WhiteNoiseTheme { LinkedDevicesContent(state, onBack = {}, actions = actions, health = health) }
        }
    }

    /** Opens the review of [signIn] and returns the answers it sends. */
    private fun review(
        signIn: UnrecognizedSignInFfi,
        mine: Boolean = false,
        onMine: () -> Unit = {},
    ): List<SignInResponseFfi> {
        val answers = mutableListOf<SignInResponseFfi>()
        compose.setUiOtherContent {
            SignInReviewDialog(
                signIn,
                { answers += it },
                onClose = {},
                mine = mine,
                onMine = onMine,
            )
        }
        return answers
    }
}
