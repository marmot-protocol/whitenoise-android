package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DeviceGroupMoveSiblingFfi
import dev.ipf.marmotkit.DeviceGroupMoveStateFfi
import dev.ipf.marmotkit.DeviceGroupMoveViewFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkChoices
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.SignInListState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Linking follows MDK's states on both devices, and only the named actions reach MDK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2000dp-mdpi")
class DeviceLinkFlowTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Only a matching code offers They match; waiting and joining never offer a way to finish. */
    @Test fun onlyComparingOffersTheyMatchOnTheNewDevice() {
        assertEquals(DeviceLinkAction.ConfirmMatch, newDeviceLinkStep(NewDeviceLinkStateFfi.Comparing(CODE)).primary)
        listOf(
            NewDeviceLinkStateFfi.WaitingForAnswer,
            NewDeviceLinkStateFfi.WaitingForOtherDevice,
            NewDeviceLinkStateFfi.Joining,
        ).forEach { state ->
            val step = newDeviceLinkStep(state)
            assertNull(state.toString(), step.primary)
            assertEquals(state.toString(), DeviceLinkAction.Cancel, step.secondary)
        }
    }

    /** With no link and nothing starting, the step offers a new attempt and no Cancel; while starting it waits. */
    @Test fun aLinkThatNeverStartedIsNotShownAsWaiting() {
        val idle = notStartedLinkStep(starting = false)
        val starting = notStartedLinkStep(starting = true)
        assertEquals(DeviceLinkAction.TryAgain, idle.primary)
        assertEquals(DeviceLinkAction.Close, idle.secondary)
        assertEquals(R.string.link_device_waiting_title, starting.title)
        assertNull(starting.primary)
    }

    /** Joining is not shown as linked: only MDK's Linked state gets the linked wording and Done. */
    @Test fun onlyLinkedSaysTheDeviceIsLinked() {
        val linked = newDeviceLinkStep(NewDeviceLinkStateFfi.Linked)
        val joining = newDeviceLinkStep(NewDeviceLinkStateFfi.Joining)
        assertEquals(R.string.link_device_linked_title, linked.title)
        assertEquals(DeviceLinkAction.Done, linked.primary)
        assertEquals(R.string.link_device_joining_title, joining.title)
    }

    /** An ended link names MDK's reason and offers a new attempt, never a resumed one. */
    @Test fun anEndedLinkNamesItsReasonAndOffersANewAttempt() {
        val reasons = DeviceLinkEndReasonFfi.entries
        val steps = reasons.map { newDeviceLinkStep(NewDeviceLinkStateFfi.Ended(it)) }
        assertEquals(reasons.size, steps.map { it.detail }.toSet().size)
        steps.forEach { step ->
            assertEquals(DeviceLinkAction.TryAgain, step.primary)
            assertEquals(DeviceLinkAction.Close, step.secondary)
            assertTrue(step.code.isEmpty())
        }
    }

    /** On the approving device, Link device and Not now are offered only while MDK shows the code. */
    @Test fun onlyComparingOffersLinkAndNotNowOnTheApprovingDevice() {
        val comparing = deviceLinkRequestStep(DeviceLinkPromptStateFfi.Comparing(CODE)) { "" }
        assertEquals(DeviceLinkAction.Link, comparing.primary)
        assertEquals(DeviceLinkAction.DontLink, comparing.secondary)
        assertEquals(CODE, comparing.code)
        listOf(
            DeviceLinkPromptStateFfi.Preparing,
            DeviceLinkPromptStateFfi.CompetingRequests,
            DeviceLinkPromptStateFfi.RateLimited(1u),
            DeviceLinkPromptStateFfi.CannotLink(listOf("x")),
            DeviceLinkPromptStateFfi.UpdateNewDevice,
            DeviceLinkPromptStateFfi.UpdateThisDevice,
            DeviceLinkPromptStateFfi.TooManyDevices,
            DeviceLinkPromptStateFfi.Linking,
        ).forEach { state ->
            val step = deviceLinkRequestStep(state) { "" }
            assertNull(state.toString(), step.primary)
            assertEquals(state.toString(), DeviceLinkAction.Close, step.secondary)
        }
    }

    /** Only explicit update instructions may blame a version, and they identify which side to update. */
    @Test fun updateInstructionsNameTheRightDevice() {
        val here = deviceLinkRequestStep(DeviceLinkPromptStateFfi.UpdateThisDevice) { "" }
        val new = deviceLinkRequestStep(DeviceLinkPromptStateFfi.UpdateNewDevice) { "" }
        val missing = deviceLinkRequestStep(DeviceLinkPromptStateFfi.CannotLink(listOf("x"))) { "" }
        val other = deviceLinkEndReason(DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE)
        assertEquals(R.string.link_request_update_this, here.detail)
        assertEquals(R.string.link_request_cannot_link, new.detail)
        assertEquals(R.string.link_request_missing_capability, missing.detail)
        assertEquals(R.string.link_device_ended_update_other, other)
        assertEquals(R.string.link_device_ended_cannot_link, deviceLinkEndReason(DeviceLinkEndReasonFfi.CANNOT_LINK))
    }

    /** Linking is not shown as linked, and each settled outcome keeps its own wording. */
    @Test fun settledRequestsReportTheirOwnOutcome() {
        val linking = deviceLinkRequestStep(DeviceLinkPromptStateFfi.Linking) { "" }
        val linked = deviceLinkRequestStep(DeviceLinkPromptStateFfi.Linked) { "" }
        val named = deviceLinkRequestStep(DeviceLinkPromptStateFfi.AddedElsewhere("Tablet", "Pixel")) { "" }
        val unnamed = deviceLinkRequestStep(DeviceLinkPromptStateFfi.AddedElsewhere("", "Pixel")) { "" }
        val ended = deviceLinkRequestStep(DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT)) { "" }
        assertEquals(R.string.link_request_linking, linking.detail)
        assertEquals(R.string.link_request_linked, linked.detail)
        assertEquals(DeviceLinkAction.Done, linked.primary)
        assertEquals(listOf("Tablet", "Pixel"), named.detailArgs)
        assertEquals(R.string.link_request_added_elsewhere_unnamed, unnamed.detail)
        assertEquals(R.string.link_device_ended_timed_out, ended.detail)
    }

    /** A rate-limited request shows the time MDK gave, formatted by the caller. */
    @Test fun aRateLimitedRequestShowsMdksRetryTime() {
        val step = deviceLinkRequestStep(DeviceLinkPromptStateFfi.RateLimited(42u)) { "at $it" }
        assertEquals(listOf("at 42"), step.detailArgs)
    }

    /** Every emoji is shown in MDK's order and announced with its position and description. */
    @Test fun theCodeIsShownInOrderWithPositions() {
        compose.setContent { WhiteNoiseTheme { DeviceLinkCode(CODE) } }
        CODE.forEachIndexed { index, emoji ->
            val spoken = context.getString(R.string.link_device_emoji_position, index + 1, CODE.size, emoji.description)
            compose.onNodeWithContentDescription(spoken).assertIsDisplayed()
        }
        compose.onAllNodesWithContentDescription("1 of", substring = true).fetchSemanticsNodes().let {
            assertEquals(1, it.size)
        }
    }

    /**
     * The code reads four over three from left to right in a right-to-left language too, so it matches a device in
     * any other language line by line.
     */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2000dp-mdpi")
    fun theCodeReadsLeftToRightFourOverThreeInRtl() {
        compose.setContent { WhiteNoiseTheme { DeviceLinkCode(CODE) } }
        val bounds =
            CODE.mapIndexed { index, emoji ->
                val position = index + 1
                val spoken =
                    context.getString(R.string.link_device_emoji_position, position, CODE.size, emoji.description)
                compose.onNodeWithContentDescription(spoken).getBoundsInRoot()
            }
        val upper = bounds.take(4)
        val lower = bounds.drop(4)
        assertTrue(upper.all { it.top == upper[0].top })
        assertTrue(lower.all { it.top == lower[0].top && it.top >= upper[0].bottom })
        listOf(upper, lower).forEach { row ->
            row.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left) }
        }
    }

    /** Link device sends the name entered on the step and both choices as entered. */
    @Test fun linkDeviceSendsTheEnteredChoices() {
        var linked: DeviceLinkChoices? = null
        request(DeviceLinkPromptStateFfi.Comparing(CODE), onLink = { linked = it })
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performScrollTo().performTextReplacement("  Desk  ")
        compose.onNodeWithTag(DEVICE_LINK_BRING_HISTORY_TAG).performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(DEVICE_LINK_ARM_DELAY_MS + 100L)
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(DeviceLinkChoices(label = "Desk", addToAllChats = true, bringHistory = false), linked)
        }
    }

    /** Locking cannot turn history back on. A new prompt starts with its own choices. */
    @Test fun historyChoiceSurvivesLockOnlyForTheSamePrompt() {
        val blocked = mutableStateOf(false)
        val request = mutableStateOf(DeviceLinkRequest("account", "first", 0L))
        var linked: DeviceLinkChoices? = null
        compose.setUiOtherContent {
            DeviceLinkApprovalGate(1, request.value, blocked.value) { draft, _ ->
                val state = DeviceLinkPromptStateFfi.Comparing(CODE)
                DeviceLinkRequestContent(state, null, { linked = it }, {}, {}, {}, draft = draft)
            }
        }
        compose.onNodeWithTag(DEVICE_LINK_BRING_HISTORY_TAG).performScrollTo().performClick()
        compose.runOnIdle { blocked.value = true }
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertDoesNotExist()
        compose.runOnIdle {
            blocked.value = false
            Snapshot.sendApplyNotifications()
        }
        val link = compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo()
        compose.mainClock.advanceTimeBy(DEVICE_LINK_ARM_DELAY_MS + 100L)
        link.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(false, linked?.bringHistory)
            request.value = request.value.copy(promptId = "second")
            Snapshot.sendApplyNotifications()
        }
        link.performScrollTo()
        compose.mainClock.advanceTimeBy(DEVICE_LINK_ARM_DELAY_MS + 100L)
        link.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, linked?.bringHistory) }
    }

    /** Both visible choices start on, as MDK offers them. */
    @Test fun bothChoicesStartOn() {
        var linked: DeviceLinkChoices? = null
        request(DeviceLinkPromptStateFfi.Comparing(CODE), onLink = { linked = it })
        val placeholder = context.getString(R.string.link_request_default_label)
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(placeholder, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_ADD_TO_CHATS_TAG).assertExists()
        compose.mainClock.advanceTimeBy(DEVICE_LINK_ARM_DELAY_MS + 100L)
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(DeviceLinkChoices(label = placeholder), linked) }
    }

    /** A name the user clears, or one of only spaces, goes back to showing the default, which is the name sent. */
    @Test fun aClearedNameFallsBackToTheShownDefault() {
        var linked: DeviceLinkChoices? = null
        request(DeviceLinkPromptStateFfi.Comparing(CODE), onLink = { linked = it })
        val placeholder = context.getString(R.string.link_request_default_label)
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performScrollTo().performTextReplacement("Desk")
        compose.onNodeWithText(placeholder, useUnmergedTree = true).assertDoesNotExist()
        listOf("", "   ").forEach { blank ->
            compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performTextReplacement(blank)
            compose.onNodeWithText(placeholder, useUnmergedTree = true).assertIsDisplayed()
        }
        compose.mainClock.advanceTimeBy(DEVICE_LINK_ARM_DELAY_MS + 100L)
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(DeviceLinkChoices(label = placeholder), linked) }
    }

    /** The name is asked for only while the code is compared, not once the request is answered or over. */
    @Test fun theNameFieldShowsOnlyWhileComparing() {
        val state = mutableStateOf<DeviceLinkPromptStateFfi>(DeviceLinkPromptStateFfi.Preparing)
        compose.setContent { WhiteNoiseTheme { DeviceLinkRequestContent(state.value, null, {}, {}, {}, {}) } }
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).assertDoesNotExist()
        compose.runOnIdle { state.value = DeviceLinkPromptStateFfi.Comparing(CODE) }
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).assertExists()
        listOf(DeviceLinkPromptStateFfi.Linking, DeviceLinkPromptStateFfi.Linked).forEach { answered ->
            compose.runOnIdle { state.value = answered }
            compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).assertDoesNotExist()
        }
    }

    /** A name over MDK's byte limit says so on the step and cannot be submitted, with the options closed. */
    @Test fun anOverlongNameCannotBeSubmitted() {
        var links = 0
        request(DeviceLinkPromptStateFfi.Comparing(CODE), onLink = { links++ })
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performScrollTo().performTextReplacement("a".repeat(65))
        compose.onNodeWithTag(DEVICE_LINK_ADD_TO_CHATS_TAG).assertExists()
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.link_request_label_too_long)).assertExists()
        compose.runOnIdle { assertEquals(0, links) }
    }

    /** A saved overlong draft only blocks Link; the user can always finish a settled request. */
    @Test fun anOverlongNameCannotTrapASettledRequest() {
        val state = mutableStateOf<DeviceLinkPromptStateFfi>(DeviceLinkPromptStateFfi.Comparing(CODE))
        var closes = 0
        compose.setContent { WhiteNoiseTheme { DeviceLinkRequestContent(state.value, null, {}, {}, {}, { closes++ }) } }
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).performScrollTo().performTextReplacement("é".repeat(33))
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().assertIsNotEnabled()
        listOf(DeviceLinkPromptStateFfi.Linked, DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT))
            .forEach { terminal ->
                compose.runOnIdle { state.value = terminal }
                compose
                    .onNodeWithTag(DEVICE_LINK_PRIMARY_TAG)
                    .performScrollTo()
                    .assertIsEnabled()
                    .performClick()
            }
        compose.runOnIdle { assertEquals(2, closes) }
    }

    /** Not now declines; Back only closes and declines nothing. */
    @Test fun notNowDeclinesAndCloseAnswersNothing() {
        var declines = 0
        var closes = 0
        request(DeviceLinkPromptStateFfi.Comparing(CODE), onDecline = { declines++ }, onClose = { closes++ })
        compose.onNodeWithTag(DEVICE_LINK_SECONDARY_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1 to 0, declines to closes) }
    }

    /** They don't match reports the mismatch and is neither a decline nor a close. */
    @Test fun differentEmojiAreReportedAndNotDeclined() {
        val answers = mutableListOf<String>()
        request(
            DeviceLinkPromptStateFfi.Comparing(CODE),
            onMismatch = { answers += "mismatch" },
            onDecline = { answers += "decline" },
            onClose = { answers += "close" },
        )
        compose
            .onNodeWithTag(DEVICE_LINK_MISMATCH_TAG)
            .performScrollTo()
            .assertTextEquals("They don’t match")
            .performClick()
        compose.runOnIdle { assertEquals(listOf("mismatch"), answers) }
    }

    /** A request that cannot be linked offers only Close, which answers nothing. */
    @Test fun aRequestThatCannotBeLinkedOnlyCloses() {
        var declines = 0
        var closes = 0
        request(DeviceLinkPromptStateFfi.TooManyDevices, onDecline = { declines++ }, onClose = { closes++ })
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_LINK_LABEL_TAG).assertDoesNotExist()
        compose.onNodeWithTag(DEVICE_LINK_SECONDARY_TAG).performClick()
        compose.runOnIdle { assertEquals(0 to 1, declines to closes) }
    }

    /** While a command runs neither action can be pressed again. */
    @Test fun actionsAreDisabledWhileACommandRuns() {
        request(DeviceLinkPromptStateFfi.Comparing(CODE), running = DeviceLinkCommand.Link)
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_LINK_MISMATCH_TAG).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag(DEVICE_LINK_SECONDARY_TAG).performScrollTo().assertIsNotEnabled()
    }

    /** The new device's actions reach the caller as the action the step named. */
    @Test fun theNewDeviceStepReportsItsActions() {
        val actions = mutableListOf<DeviceLinkAction>()
        compose.setUiOtherContent {
            LinkThisDeviceContent(
                step = newDeviceLinkStep(NewDeviceLinkStateFfi.Comparing(CODE)),
                running = null,
                onBack = {},
                onAction = { actions += it },
            )
        }
        listOf(DEVICE_LINK_PRIMARY_TAG, DEVICE_LINK_MISMATCH_TAG, DEVICE_LINK_SECONDARY_TAG).forEach { tag ->
            compose
                .onNodeWithTag(tag)
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
        }
        val expected = listOf(DeviceLinkAction.ConfirmMatch, DeviceLinkAction.DontMatch, DeviceLinkAction.Cancel)
        compose.runOnIdle { assertEquals(expected, actions) }
    }

    /** Link this device is offered once the roster is read and lists no sibling. */
    @Test fun linkThisDeviceIsOfferedWhenNoSiblingIsLinked() {
        var starts = 0
        val onlySelf = LinkedDeviceRoster(fixtureDevice("self", isThisDevice = true), emptyList(), emptyList())
        roster(LinkedDeviceRosterState(roster = onlySelf), onLinkThisDevice = { starts++ })
        compose.onNodeWithTag(LINKED_DEVICES_LINK_THIS_TAG).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
        compose.onNodeWithText(context.getString(R.string.link_device_add_steps)).assertExists()
    }

    /** An account that already has a sibling is offered a move, worded as one, beside the steps for adding a device. */
    @Test fun aLinkedAccountIsOfferedAMove() {
        roster(fixtureRosterState())
        compose.onNodeWithTag(LINKED_DEVICES_LINK_THIS_TAG).assertExists()
        compose.onNodeWithText(context.getString(R.string.device_move_title)).assertExists()
        compose.onNodeWithText(context.getString(R.string.link_device_this_title)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.link_device_add_steps)).assertExists()
    }

    /** While a device this one approved is still joining, the move stays offered with a note to let it finish. */
    @Test fun aMoveIsOfferedWithANoteWhileAnApprovedDeviceIsStillJoining() {
        roster(fixtureRosterState(), LinkedDevicesLinking(approvedLinkJoining = true))
        compose.onNodeWithText(context.getString(R.string.device_move_title)).assertExists()
        compose.onNodeWithTag(LINKED_DEVICES_MOVE_FINISH_LINKING_TAG).assertExists()
    }

    @Test fun aMoveCarriesNoNoteWhenNoApprovedDeviceIsJoining() {
        roster(fixtureRosterState())
        compose.onNodeWithTag(LINKED_DEVICES_MOVE_FINISH_LINKING_TAG).assertDoesNotExist()
    }

    /** While a move is pending no further move is offered, because MDK accepts none. */
    @Test fun noMoveIsOfferedWhileOneIsPending() {
        listOf(DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME, DeviceGroupMoveStateFfi.JOINING).forEach { state ->
            assertTrue(move(state).pending())
        }
        listOf(DeviceGroupMoveStateFfi.MADE, DeviceGroupMoveStateFfi.FAILED).forEach { state ->
            assertFalse(move(state).pending())
        }
        roster(fixtureRosterState(), LinkedDevicesLinking(moves = listOf(move(DeviceGroupMoveStateFfi.JOINING))))
        compose.onNodeWithTag(LINKED_DEVICES_LINK_THIS_TAG).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.device_move_joining)).assertExists()
    }

    /** Waiting and joining are never worded as moved, and a failed move says the earlier trust stands. */
    @Test fun onlyAMadeMoveSaysTheDeviceMoved() {
        assertEquals(R.string.device_move_waiting, deviceMoveStateLabel(DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME))
        assertEquals(R.string.device_move_joining, deviceMoveStateLabel(DeviceGroupMoveStateFfi.JOINING))
        assertEquals(R.string.device_move_made, deviceMoveStateLabel(DeviceGroupMoveStateFfi.MADE))
        assertEquals(R.string.device_move_failed, deviceMoveStateLabel(DeviceGroupMoveStateFfi.FAILED))
    }

    /** Only a reminder MDK still suppresses is shown, and dismissing it names its move and device. */
    @Test fun dismissingAReminderNamesItsMoveAndDevice() {
        val dismissed = mutableListOf<Pair<String, String>>()
        val made =
            move(
                DeviceGroupMoveStateFfi.MADE,
                siblings =
                    listOf(
                        DeviceGroupMoveSiblingFfi("left", "Laptop", questionSuppressed = true),
                        DeviceGroupMoveSiblingFfi("gone", "Old", questionSuppressed = false),
                    ),
                overridden = listOf("slot"),
            )
        compose.setUiOtherContent {
            LinkedDevicesContent(
                state = fixtureRosterState(),
                onBack = {},
                linking = LinkedDevicesLinking(moves = listOf(made)),
                actions = LinkedDevicesActions(onDismissMoveSibling = { id, slot -> dismissed += id to slot }),
            )
        }
        compose.onNodeWithText(context.getString(R.string.device_move_old_sibling, "Laptop")).assertExists()
        compose.onNodeWithText(context.getString(R.string.device_move_overridden)).assertExists()
        compose.onNodeWithTag("linked_devices.move.dismiss.gone").assertDoesNotExist()
        compose.onNodeWithTag("linked_devices.move.dismiss.left").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("move-1" to "left"), dismissed) }
    }

    /** Link this device is not offered before the roster is read or after a failed read. */
    @Test fun linkThisDeviceWaitsForTheRoster() {
        roster(LinkedDeviceRosterState(readFailed = true))
        compose.onNodeWithTag(LINKED_DEVICES_LINK_THIS_TAG).assertDoesNotExist()
    }

    /** An earlier sign-in can still be pending after this phone has linked with another sibling. */
    @Test fun earlierSignInOnLinkedPhoneDoesNotAdvertiseTheHiddenLinkRow() {
        val before = signIn("earlier", beforeThisDevice = true)
        val state = mutableStateOf(fixtureRosterState())
        val link = mutableStateOf<NewDeviceLinkStateFfi?>(null)
        val showSignIns = mutableStateOf(false)
        compose.setUiOtherContent {
            val linkHere = state.value.showsLinkThisDevice(link.value)
            val review =
                SignInReviewState(
                    SignInListState(listOf(before), loaded = true),
                    mine = setOf("earlier"),
                    linkHere = linkHere,
                )
            if (showSignIns.value) {
                SignInReviewPage(review, SignInReviewActions()) { showSignIns.value = false }
            } else {
                LinkedDevicesContent(
                    state.value,
                    onBack = {},
                    linking = LinkedDevicesLinking(newDevice = link.value),
                    health = LinkedDevicesHealth(review = review),
                    onOpenSignInReview = { showSignIns.value = true },
                )
            }
        }
        val linkRow = compose.onNodeWithText(context.getString(R.string.link_device_this_title))
        linkRow.assertDoesNotExist()
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).performClick()
        val here = compose.onNodeWithText(context.getString(R.string.sign_in_link_here), substring = true)
        val elsewhere = compose.onNodeWithText(context.getString(R.string.sign_in_link_there), substring = true)
        here.assertDoesNotExist()
        elsewhere.assertExists()
        compose.runOnIdle { link.value = NewDeviceLinkStateFfi.WaitingForAnswer }
        here.assertExists()
        elsewhere.assertDoesNotExist()
        compose.runOnIdle {
            link.value = null
            state.value = LinkedDeviceRosterState()
        }
        here.assertDoesNotExist()
        compose.runOnIdle {
            val self = fixtureDevice("this", isThisDevice = true)
            state.value = LinkedDeviceRosterState(roster = LinkedDeviceRoster(self, emptyList(), emptyList()))
        }
        here.assertExists()
    }

    /** Before an answer arrives there is no code to compare yet. */
    @Test fun waitingForAnswerNamesTheOtherDevice() {
        roster(fixtureRosterState(), LinkedDevicesLinking(newDevice = NewDeviceLinkStateFfi.WaitingForAnswer))
        val waiting = context.getString(R.string.link_device_waiting_other_title)
        val compare = context.getString(R.string.link_device_compare_title)
        compose.onNodeWithText(waiting, substring = true).assertExists()
        compose.onNodeWithText(compare, substring = true).assertDoesNotExist()
    }

    /** The Devices row points back to the comparison as soon as MDK has the emoji. */
    @Test fun comparingRowReturnsToTheEmoji() {
        var opened = false
        val linking = LinkedDevicesLinking(newDevice = NewDeviceLinkStateFfi.Comparing(CODE))
        roster(fixtureRosterState(), linking) { opened = true }
        val compare = context.getString(R.string.link_device_compare_title)
        compose.onNodeWithText(compare, substring = true).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(opened) }
    }

    /** A link under way keeps its way back in and says it is in progress. */
    @Test fun aLinkUnderWayCanBeReopened() {
        roster(fixtureRosterState(), LinkedDevicesLinking(newDevice = NewDeviceLinkStateFfi.WaitingForOtherDevice))
        compose.onNodeWithTag(LINKED_DEVICES_LINK_THIS_TAG).assertExists()
        compose.onNodeWithText(context.getString(R.string.link_device_in_progress), substring = true).assertExists()
    }

    /** A finished or ended link is not treated as under way. */
    @Test fun finishedLinksAreNotUnderWay() {
        assertFalse(null.inProgress())
        assertFalse(NewDeviceLinkStateFfi.Linked.inProgress())
        assertFalse(NewDeviceLinkStateFfi.Ended(DeviceLinkEndReasonFfi.CANCELLED).inProgress())
        assertTrue(NewDeviceLinkStateFfi.Joining.inProgress())
    }

    /** An external-signer account answers a request like any other, told only that its signer app will ask. */
    @Test fun theRequestComparisonSaysAnExternalSignerAppWillAsk() {
        val external = mutableStateOf(true)
        compose.setContent {
            WhiteNoiseTheme {
                DeviceLinkRequestContent(
                    DeviceLinkPromptStateFfi.Comparing(CODE),
                    null,
                    {},
                    {},
                    {},
                    {},
                    externalSigner = external.value,
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.link_device_signer_approves)).assertExists()
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertExists()
        compose.runOnIdle { external.value = false }
        compose.onNodeWithTag(DEVICE_LINK_SIGNER_NOTE_TAG).assertDoesNotExist()
    }

    /** The new device of an external-signer account says the signer app will ask only while the code is compared. */
    @Test fun theNewDeviceComparisonSaysAnExternalSignerAppWillAsk() {
        val state = mutableStateOf<NewDeviceLinkStateFfi>(NewDeviceLinkStateFfi.Comparing(CODE))
        compose.setUiOtherContent {
            LinkThisDeviceContent(newDeviceLinkStep(state.value), null, {}, {}, externalSigner = true)
        }
        compose.onNodeWithTag(DEVICE_LINK_SIGNER_NOTE_TAG).assertExists()
        compose.runOnIdle { state.value = NewDeviceLinkStateFfi.Linked }
        compose.onNodeWithTag(DEVICE_LINK_SIGNER_NOTE_TAG).assertDoesNotExist()
    }

    /** A request on another profile is announced with that profile's name; Review and Not now are distinct. */
    @Test fun aRequestOnAnotherProfileIsAnnouncedNotAnswered() {
        var reviews = 0
        var hides = 0
        val open = mutableStateOf(true)
        compose.setContent {
            WhiteNoiseTheme {
                if (open.value) DeviceLinkOtherProfileDialog("Work", onReview = { reviews++ }, onNotNow = { hides++ })
            }
        }
        compose.onNodeWithText(context.getString(R.string.link_request_other_profile, "Work")).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_REVIEW_TAG).performClick()
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithText(context.getString(R.string.link_request_not_now)).performClick()
        compose.runOnIdle { assertEquals(1 to 1, reviews to hides) }
    }

    /** Renders the approving device's request for [state]. */
    private fun request(
        state: DeviceLinkPromptStateFfi,
        running: DeviceLinkCommand? = null,
        onLink: (DeviceLinkChoices) -> Unit = {},
        onMismatch: () -> Unit = {},
        onDecline: () -> Unit = {},
        onClose: () -> Unit = {},
    ) {
        compose.setContent {
            WhiteNoiseTheme { DeviceLinkRequestContent(state, running, onLink, onMismatch, onDecline, onClose) }
        }
    }

    /** Renders the roster screen with its linking section. */
    private fun roster(
        state: LinkedDeviceRosterState,
        linking: LinkedDevicesLinking = LinkedDevicesLinking(),
        onLinkThisDevice: () -> Unit = {},
    ) {
        compose.setUiOtherContent {
            LinkedDevicesContent(state, {}, linking, LinkedDevicesActions(onLinkThisDevice = onLinkThisDevice))
        }
    }

    private companion object {
        val CODE = fixtureCode()

        /** A move in [state] with the given reminders and overridden rejections. */
        fun move(
            state: DeviceGroupMoveStateFfi,
            siblings: List<DeviceGroupMoveSiblingFfi> = emptyList(),
            overridden: List<String> = emptyList(),
        ) = DeviceGroupMoveViewFfi("move-1", state, siblings, overridden)
    }
}
