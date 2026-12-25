package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A linked-device change or sign-in answer finishes, or reports its failure, after its page closes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class LinkedDeviceActionAfterCloseTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Ends the held native call: with a value it succeeds, with a throwable it fails. */
    private val answer = CompletableDeferred<Unit>()
    private val started = CopyOnWriteArrayList<String>()
    private val finished = CopyOnWriteArrayList<String>()
    private val linkReads = AtomicInteger()
    private val native = HeldNative()
    private val state =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT, "ab".repeat(32))),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", native),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )
    private lateinit var shownManagement: DeviceManagement
    private var open by mutableStateOf(true)
    private var wholeScreen by mutableStateOf(false)
    private var rejecting by mutableStateOf<String?>(null)
    private var repairing by mutableStateOf(false)

    /** Closing the page during a rename neither cancels it nor shows a notice. */
    @Test fun aRenameFinishesAfterThePageCloses() {
        showPage()
        rename()

        closePage()
        answer.complete(Unit)

        await { finished.isNotEmpty() }
        assertEquals(listOf("rename:$SLOT:Desk"), finished)
        assertNull(state.toast)
    }

    /** A rename that fails after the page closed says so. */
    @Test fun aRenameFailureAfterThePageClosesIsShown() {
        showPage()
        rename()

        closePage()
        answer.completeExceptionally(MarmotKitException.TransportClosed())

        await { state.toast != null }
        assertEquals(AppText.Resource(R.string.device_action_failed), state.toast?.title)
    }

    /** A failure that lands in the frame that closes the page, before it could be shown, is still shown. */
    @Test fun aFailureJustBeforeThePageClosesIsShown() {
        showPage()
        rename()

        compose.mainClock.autoAdvance = false
        answer.completeExceptionally(MarmotKitException.TransportClosed())
        await { shownManagement.devices.failure != null }
        assertNull(state.toast)
        open = false
        compose.mainClock.autoAdvance = true

        await { state.toast != null }
        assertEquals(AppText.Resource(R.string.device_action_failed), state.toast?.title)
    }

    /** A removal MDK refuses after the page closed says the device is still linked. */
    @Test fun aRefusedRemovalAfterThePageClosesIsShown() {
        showPage()
        remove()

        closePage()
        answer.completeExceptionally(MarmotKitException.Runtime("device group refused: device_link_pending"))

        await { state.toast != null }
        assertEquals(AppText.Resource(R.string.device_action_link_pending), state.toast?.title)
        assertEquals(AppText.Resource(R.string.device_link_pending_next_step), state.toast?.detail)
    }

    /** A page reopened during a removal shows it, blocks a second one and gives the refusal its advice once. */
    @Test fun aReopenedPageShowsTheRemovalUnderWayAndItsRefusal() {
        showPage()
        remove()

        closePage()
        open = true
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().assertIsNotEnabled()

        answer.completeExceptionally(MarmotKitException.Runtime("device group refused: device_link_pending"))
        await { shown(hasText(context.getString(R.string.device_action_link_pending))) }
        closePage()
        assertNull(state.toast)
        assertEquals(listOf("remove:$SLOT"), started)
    }

    /** Saying a sign-in was someone else reports its failure after the page closes. */
    @Test fun aFailedSignInAnswerAfterThePageClosesIsShown() {
        showPage()
        rejecting = SLOT
        await { shown(hasTestTag(SIGN_IN_REJECT_CONFIRM_TAG)) }
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).performClick()
        await { started.isNotEmpty() }

        closePage()
        answer.completeExceptionally(MarmotKitException.TransportClosed())

        await { state.toast != null }
        assertEquals(AppText.Resource(R.string.sign_in_answer_failed), state.toast?.title)
    }

    /** Closing the page after a repair discarded the old link still publishes the fresh KeyPackage. */
    @Test fun aRepairPublishesAfterThePageCloses() {
        showPage()
        repair()

        closePage()
        answer.complete(Unit)

        await { finished.size == 2 }
        assertEquals(listOf("discard", "publish"), finished)
        assertNull(state.toast)
    }

    /** Devices reopened during a repair reads the link again when it ends, as MDK announces only the roster. */
    @Test fun devicesReopenedDuringARepairReadsTheLinkAgain() {
        showPage()
        repair()

        closePage()
        wholeScreen = true
        open = true
        await { linkReads.get() > 0 }
        compose.waitForIdle()
        assertEquals("opening reads once", 1, linkReads.get())

        answer.complete(Unit)
        await { finished.size == 2 }
        await { linkReads.get() > 1 }
    }

    /** Shows a device's page with the dialogs of the roster, bound as the app binds them. */
    private fun showPage() {
        compose.setUiOtherContent {
            when {
                !open -> Unit
                wholeScreen -> LinkedDevicesScreen(state, onBack = {})
                else -> Page()
            }
        }
        compose.waitForIdle()
    }

    /** The parts of Devices that start an action, without authentication. */
    @Composable
    private fun Page() {
        val management = checkNotNull(rememberDeviceManagement(state)).also { shownManagement = it }
        DeviceManagementFailureEffect(state, management, roster = null)
        LinkedDeviceDetailRoute(
            device = fixtureDevice(SLOT, label = "Tablet"),
            management = management,
            scope = rememberCoroutineScope(),
            auth = { _, onVerified -> onVerified() },
            onClose = { open = false },
        )
        LinkedDevicesDialogs(
            management = management,
            auth = { _, onVerified -> onVerified() },
            rejectingSlot = rejecting,
            repairing = repairing,
            onRepaired = {},
            onClose = {
                rejecting = null
                repairing = false
            },
        )
    }

    /** Renames the device to Desk and waits until the rename reached the native engine. */
    private fun rename() {
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_TAG).performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_FIELD_TAG).performTextReplacement("Desk")
        compose.onNodeWithTag(DEVICE_DETAIL_RENAME_SAVE_TAG).performClick()
        await { started.isNotEmpty() }
    }

    /** Confirms removing the device and waits until the removal reached the native engine. */
    private fun remove() {
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
        await { started.isNotEmpty() }
    }

    /** Confirms the repair and waits until discarding the old link reached the native engine. */
    private fun repair() {
        repairing = true
        compose.onNodeWithTag(LINKED_DEVICES_REPAIR_CONFIRM_TAG).performClick()
        await { started.isNotEmpty() }
    }

    /** Takes the page away, which ends every scope it owns. */
    private fun closePage() {
        open = false
        compose.waitForIdle()
        compose.onNodeWithTag(DEVICE_DETAIL_LIST_TAG).assertDoesNotExist()
    }

    /** Whether anything on screen matches [matcher]. */
    private fun shown(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    /**
     * Runs main-thread work until [condition] holds. It delivers state writes itself, because Compose's process-wide
     * delivery stays stuck once an earlier test ends with one still queued, and then the page would never recompose.
     */
    private fun await(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    /** Holds the first native change until [answer]. A caller that is cancelled first never sees it finish. */
    private inner class HeldNative : MarmotInterface by unusedNative() {
        /** Records [change] when it starts and again once [answer] allows it. */
        private suspend fun held(change: String) {
            started += change
            answer.await()
            finished += change
        }

        override suspend fun renameLinkedDevice(
            accountRef: String,
            slotIdHex: String,
            label: String,
        ) = held("rename:$slotIdHex:$label")

        override suspend fun removeLinkedDevice(
            accountRef: String,
            slotIdHex: String,
        ) = held("remove:$slotIdHex")

        override suspend fun answerSignIn(
            accountRef: String,
            slotIdHex: String,
            response: SignInResponseFfi,
        ) = held("answer:$slotIdHex:$response")

        override suspend fun resetDeviceGroupForRepair(accountRef: String): DeviceLinkSnapshotFfi {
            held("discard")
            return DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
        }

        override suspend fun rotateKeyPackage(accountRef: String): ULong {
            finished += "publish"
            return 1uL
        }

        /** Opens a quiet stream. A stream that fails is retried, and each retry would read the link again. */
        override fun subscribeEvents(): EventsSubscription = nativeHandleStub(QuietEvents::class.java)

        /** Counts each read of the link state. */
        override suspend fun deviceLinkSnapshot(accountRef: String): DeviceLinkSnapshotFfi {
            linkReads.incrementAndGet()
            return DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
        }

        override suspend fun unrecognizedSignIns(accountRef: String): List<UnrecognizedSignInFfi> = listOf(signIn(SLOT))
    }

    /** Delivers no event and has no native handle to release. */
    private class QuietEvents : EventsSubscription(NoPointer) {
        /** Never returns an event. */
        override suspend fun next(): MarmotEventFfi? = awaitCancellation()

        /** Does nothing, as there is no handle. */
        override fun destroy() = Unit

        /** Does nothing, as there is no handle. */
        override fun close() = Unit
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val SLOT = "tablet"
        const val WAIT_MS = 15_000L

        /** Fails every native call a test does not script; reads then keep what is shown. */
        fun unusedNative() =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                throw UnsupportedOperationException("Unused native test call: ${method.name}")
            } as MarmotInterface
    }
}
