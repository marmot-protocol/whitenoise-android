package dev.ipf.whitenoise.android.ui.devices

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cancelLinkAfterProfileSwitch
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.lang.reflect.Proxy

/** "They don't match" tells MDK that the emoji differ, through the screens and bindings the app uses on each device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class DeviceLinkMismatchTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var snapshot = DeviceLinkSnapshotFfi(null, emptyList(), emptyList())
    private val answers = mutableListOf<String>()
    private var reportFails = false

    /** The new device reports the mismatch, does not cancel, and says the emoji differed. */
    @Test fun theNewDeviceReportsTheMismatch() {
        snapshot = newDevice(NewDeviceLinkStateFfi.Comparing(fixtureCode()))
        val controller = DeviceLinkController(ACCOUNT, RuntimeDeviceLink(app()))
        runBlocking { controller.refreshLink() }
        compose.setContent {
            WhiteNoiseTheme { LinkThisDeviceRoute(controller = controller, onClose = {}, onStartNewLink = {}) }
        }

        tapMismatch()

        assertEquals(listOf("reportDeviceLinkMismatch $ACCOUNT"), answers)
        compose.onNodeWithText(text(R.string.link_device_ended_codes_differ)).assertExists()
    }

    /** A reported mismatch ended the link. One that never reached MDK left it open, so a profile switch cancels it. */
    @Test fun aMismatchThatDidNotReachMdkLeavesTheLinkCancellable() =
        runBlocking {
            val app = app()
            val link = RuntimeDeviceLink(app)
            app.unconfirmedLinkOwner = ACCOUNT to app.runtimeGeneration
            link.reportDeviceLinkMismatch(ACCOUNT)
            app.cancelLinkAfterProfileSwitch(ACCOUNT)
            assertEquals(listOf("reportDeviceLinkMismatch $ACCOUNT"), answers)

            answers.clear()
            reportFails = true
            app.unconfirmedLinkOwner = ACCOUNT to app.runtimeGeneration
            assertTrue(runCatching { link.reportDeviceLinkMismatch(ACCOUNT) }.isFailure)
            app.cancelLinkAfterProfileSwitch(ACCOUNT)
            assertEquals(listOf("reportDeviceLinkMismatch $ACCOUNT", "cancelDeviceLink $ACCOUNT"), answers)
        }

    /** The approving device reports the mismatch, does not decline, says so, and counts one refused request. */
    @Test fun theApprovingDeviceReportsTheMismatchAndCountsOneRefusal() {
        // A phone without a screen lock shows the emoji as soon as the user says the new device is with them.
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(false)
        snapshot = request("p1")
        val app = app()
        val watcher = app.deviceLinkRequests
        runBlocking { watcher.refresh(listOf(ACCOUNT)) }
        val first = requireNotNull(watcher.queue.notice)
        assertFalse(first.repeated)
        watcher.open(first)
        compose.setContent { WhiteNoiseTheme { DeviceLinkRequestHost(app, blocked = false) } }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(SystemClock.uptimeMillis() + 100L)
        compose.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performScrollTo().performClick()
        compose.waitForIdle()

        tapMismatch()

        assertEquals(listOf("reportDeviceLinkPromptMismatch $ACCOUNT p1"), answers)
        compose.onNodeWithText(text(R.string.link_device_ended_codes_differ)).assertExists()
        assertEquals(listOf("p1"), refusedPrompts())

        snapshot = request("p2")
        runBlocking { watcher.refresh(listOf(ACCOUNT)) }
        assertTrue(
            watcher.queue.requests
                .single()
                .repeated,
        )
        assertEquals(listOf("p1"), refusedPrompts())
    }

    /** Taps the answer that the emoji differ and waits until the answer is on screen. */
    private fun tapMismatch() {
        compose.onNodeWithTag(DEVICE_LINK_MISMATCH_TAG).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun text(
        @StringRes id: Int,
    ) = context.getString(id)

    /** The prompts that the stored history counts as refused. */
    private fun refusedPrompts(): List<String> =
        context
            .getSharedPreferences("device_link_request_history", Context.MODE_PRIVATE)
            .getStringSet(ACCOUNT, emptySet())
            .orEmpty()
            .map { it.substringAfterLast(':') }

    /** An app whose MDK ends the link as a mismatch when told of one, and fails on every other link command. */
    private fun app(): WhiteNoiseAppState {
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "deviceLinkSnapshot" -> snapshot
                    "reportDeviceLinkMismatch" -> {
                        answers += "${method.name} ${arguments[0]}"
                        check(!reportFails) { "MDK did not get the report" }
                        newDevice(NewDeviceLinkStateFfi.Ended(CODES_DIFFER)).also { snapshot = it }
                    }
                    "cancelDeviceLink" -> {
                        answers += "${method.name} ${arguments[0]}"
                        snapshot
                    }
                    "reportDeviceLinkPromptMismatch" -> {
                        answers += "${method.name} ${arguments[0]} ${arguments[1]}"
                        request("p1", DeviceLinkPromptStateFfi.Ended(CODES_DIFFER)).also { snapshot = it }
                    }
                    "toString" -> "DeviceLinkMismatchProxy"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Simulated unavailable call: ${method.name}")
                }
            } as MarmotInterface
        val summary = AccountSummaryFfi(ACCOUNT, "aa".repeat(32), true, false, false, true, false)
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { summary.accountIdHex },
            accounts = listOf(summary),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("device-link-mismatch-test", native),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )
    }

    private companion object {
        const val ACCOUNT = "mismatch"
        val CODES_DIFFER = DeviceLinkEndReasonFfi.CODES_DIFFER

        /** What MDK reports on a device that is being linked. */
        fun newDevice(state: NewDeviceLinkStateFfi) = DeviceLinkSnapshotFfi(state, emptyList(), emptyList())

        /** What MDK reports on a device that is asked to approve the link [id]. */
        fun request(
            id: String,
            state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Comparing(fixtureCode()),
        ) = DeviceLinkSnapshotFfi(null, listOf(DeviceLinkPromptFfi(id, null, 1uL, state)), emptyList())
    }
}
