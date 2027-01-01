package dev.ipf.whitenoise.android.ui.devices

import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementNative
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.ui.common.PeerKeyCard
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

/** Answers the sign-in, link request and contact key questions on a phone without a real account or its links. */
@RunWith(AndroidJUnit4::class)
class LinkedDeviceQuestionsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** No asks first, Cancel answers nothing, and a sign-in linked elsewhere meanwhile takes the question away. */
    @Test
    fun linkingElsewhereWithdrawsTheRejection() {
        val fixture = mountSignIn()
        openSignInReview()
        compose.onNodeWithText(text(R.string.sign_in_question_new)).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithText(text(R.string.sign_in_reject_warning)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.cancel)).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()

        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertIsDisplayed()
        compose.runOnIdle {
            fixture.current = listOf(signIn().copy(state = UnrecognizedSignInStateFfi.LINKED_ELSEWHERE))
            runBlocking { fixture.controller.refresh() }
        }
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).assertDoesNotExist()
        compose.runOnIdle { assertTrue(fixture.sent.isEmpty()) }
    }

    /** Yes rejects nothing and leaves the row saying how to link the device. */
    @Test
    fun recognizingASignInSaysHowToLinkIt() {
        val fixture = mountSignIn()
        openSignInReview()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_MINE_TAG).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.sign_in_mine_state)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.sign_in_link_there), substring = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.NOT_NOW), fixture.sent) }
    }

    /** The repeated request warning hides the code and Link, and each of its answers does only what it says. */
    @Test
    fun repeatedLinkRequestOffersReviewAndNeverLink() {
        var reviewed = 0
        var linked = 0
        var declined = 0
        compose.setContent {
            WhiteNoiseTheme {
                var open by remember { mutableStateOf(false) }
                if (open) {
                    DeviceLinkRequestContent(
                        state = DeviceLinkPromptStateFfi.Comparing(List(7) { DeviceLinkEmojiFfi("🦊", "fox") }),
                        running = null,
                        onLink = { linked++ },
                        onMismatch = {},
                        onDecline = { declined++ },
                        onClose = {},
                        repeated = true,
                        onReviewDevices = { reviewed++ },
                    )
                } else {
                    DeviceLinkRequestBanner(repeated = true, null, onReview = { open = true }, onNotNow = {})
                }
            }
        }
        compose.onNodeWithText(text(R.string.link_request_repeated_title)).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_REQUEST_NOTICE_REVIEW_TAG).performClick()
        compose.onNodeWithText(text(R.string.link_request_repeated_title)).assertIsDisplayed()
        compose.onNodeWithTag(DEVICE_LINK_CODE_TAG).assertDoesNotExist()
        compose
            .onNodeWithTag(DEVICE_LINK_SECONDARY_TAG)
            .assertIsDisplayed()
            .assertTextEquals(text(R.string.link_request_dont_link))
            .performClick()
        compose.runOnIdle {
            assertEquals(1, declined)
            assertEquals(0, reviewed)
        }
        compose
            .onNodeWithTag(DEVICE_LINK_PRIMARY_TAG)
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertTextEquals(text(R.string.link_request_review_devices))
            .performClick()
        compose.runOnIdle {
            assertEquals(1, reviewed)
            assertEquals(1, declined)
            assertEquals(0, linked)
        }
    }

    /** Hiding a changed contact key opens the info dialog and never accepts the new key. */
    @Test
    fun hidingAChangedKeyAsksFirst() {
        val decisions = mutableListOf<PeerKeyDecision>()
        compose.setContent {
            WhiteNoiseTheme {
                PeerKeyCard(changedKey(), "npub1" + "a".repeat(58), busy = false, failed = false) { decisions += it }
            }
        }
        compose.onNodeWithTag("peer.key.warning").performClick()
        compose.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        compose.onNodeWithTag("confirmation.cancel").performClick()
        compose.runOnIdle { assertTrue(decisions.isEmpty()) }
        compose.onNodeWithTag("peer.key.warning").performClick()
        compose.onNodeWithTag("confirmation.confirm").performClick()
        compose.runOnIdle { assertEquals(listOf(PeerKeyDecision.DISMISS), decisions) }
    }

    /** Shows the production Devices list, dialogs and answers over one waiting sign-in. */
    private fun mountSignIn(): SignInFixture {
        val fixture = SignInFixture()
        runBlocking { fixture.controller.refresh() }
        val management =
            DeviceManagement(LinkedDeviceManagementController(ACCOUNT, unusedManagement()), fixture.controller)
        compose.setContent {
            WhiteNoiseTheme {
                val scope = rememberCoroutineScope()
                var rejecting by remember { mutableStateOf<String?>(null) }
                var showSignIns by remember { mutableStateOf(false) }
                val review = SignInReviewState(fixture.controller.list, mine = fixture.mine.value)
                val reviewActions = signInReviewActions(management, scope) { rejecting = it.rejectingSlot }
                if (showSignIns) {
                    SignInReviewPage(review, reviewActions) { showSignIns = false }
                } else {
                    LinkedDevicesContent(
                        LinkedDeviceRosterState(),
                        onBack = {},
                        health = LinkedDevicesHealth(review = review),
                        actions = LinkedDevicesActions(review = reviewActions),
                        showLoading = false,
                        onOpenSignInReview = { showSignIns = true },
                    )
                }
                LinkedDevicesDialogs(
                    management = management,
                    auth = DeviceLinkActionAuth { _, _ -> },
                    rejectingSlot = rejecting,
                    repairing = false,
                    onRepaired = {},
                    onClose = { rejecting = null },
                )
            }
        }
        return fixture
    }

    /** Opens the focused Sign-ins review sheet from the hub row. */
    private fun openSignInReview() {
        compose.onNodeWithTag(LINKED_DEVICES_LIST_TAG).performScrollToNode(hasTestTag(SIGN_INS_REVIEW_ROW_TAG))
        compose.onNodeWithTag(SIGN_INS_REVIEW_ROW_TAG).assertIsDisplayed().performClick()
    }

    /** Resolves copy from the installed app, so the test follows the phone's language. */
    private fun text(
        @StringRes id: Int,
    ): String = compose.activity.getString(id)

    /** One waiting sign-in behind the production controller, recording every answer sent to MDK. */
    private class SignInFixture : SignInReviewNative {
        var current = listOf(signIn())
        val sent = mutableListOf<SignInResponseFfi>()
        val mine = mutableStateOf(emptySet<String>())
        val controller = SignInReviewController(ACCOUNT, this, keepMine = { mine.value += it })

        /** Returns whatever the test last put in [current]. */
        override suspend fun unrecognizedSignIns(accountRef: String) = current

        /** Finds nothing newer than [current]. */
        override suspend fun checkSignIns(accountRef: String) = current

        /** Records the answer without changing [current], as MDK reports the result on the next refresh. */
        override suspend fun answerSignIn(
            accountRef: String,
            slotIdHex: String,
            response: SignInResponseFfi,
        ) {
            sent += response
        }

        /** Keeps the separate secret key warning off this screen. */
        override suspend fun compromiseWarning(accountRef: String) = emptyList<CompromiseWarningItemFfi>()

        override suspend fun dismissCompromiseWarning(accountRef: String) = Unit

        /** The account has never started fresh. */
        override suspend fun startedFresh(accountRef: String) = false

        override suspend fun startFresh(accountRef: String) = Unit
    }

    private companion object {
        const val ACCOUNT = "disposable"

        /** A signed-in device this one does not recognize, still waiting for an answer. */
        fun signIn() =
            UnrecognizedSignInFfi(
                slotIdHex = "ab".repeat(32),
                client = "White Noise",
                appearedAt = 1_790_000_000uL,
                lastSeenAt = 1_790_000_000uL,
                beforeThisDevice = false,
                signedIn = true,
                state = UnrecognizedSignInStateFfi.PROMPT,
                linkedBySlotIdHex = null,
                previouslyLinkedHere = false,
                otherPqKey = true,
            )

        /** Different fingerprints, so the notice reports a change and not a missing key. */
        fun changedKey() =
            PeerKeyNotice(
                PeerPqKeyAlertFfi(
                    accountIdHex = "a".repeat(64),
                    observedPqKeyHashHex = "b".repeat(64),
                    pinnedPqKeyHashHex = "c".repeat(64),
                    groupIdHex = "d".repeat(64),
                    leafIndex = 1u,
                    source = PeerPqKeyAlertSourceFfi.COMMIT,
                    firstSeenAt = 10uL,
                ),
                held = false,
            )

        /** These questions must never reach device management. */
        fun unusedManagement(): LinkedDeviceManagementNative =
            Proxy.newProxyInstance(
                LinkedDeviceManagementNative::class.java.classLoader,
                arrayOf(LinkedDeviceManagementNative::class.java),
            ) { _, method, _ -> error("Unexpected ${method.name}") } as LinkedDeviceManagementNative
    }
}
