package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Readiness can contain member identities. Never publish it for a runtime that was replaced during the read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationAccountDevicesReadinessTest {
    /** The real controller reads MDK's result, then rejects the same result when its runtime changed in flight. */
    @Test
    fun aReadinessResultFromTheReplacedRuntimeDoesNotPublish() =
        runTest {
            val ref = ConversationTimelineTestIds.ACCOUNT_REF
            val id = ConversationTimelineTestIds.ACCOUNT_ID
            val blocker = AccountDevicesBlockerFfi("b".repeat(64), AccountDevicesBlockFfi.NEEDS_UPDATE)
            val readiness =
                AccountDevicesReadinessFfi(AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE, null, listOf(blocker))
            var beforeReply: () -> Unit = {}
            val native =
                readinessRuntime {
                    beforeReply()
                    readiness
                }
            val state =
                WhiteNoiseAppState(
                    context = ApplicationProvider.getApplicationContext(),
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                    accountIdHexResolver = { id },
                    accounts = listOf(AccountSummaryFfi(ref, id, true, false, false, true, false)),
                    activeAccountRef = ref,
                    initialMarmotRuntime = AppMarmotRuntime("readiness-test", native),
                    marmotIoDispatcher = StandardTestDispatcher(testScheduler),
                )
            val group = conversationTimelineTestGroup()
            val members = conversationTimelineMemberSnapshot()
            val controller = ConversationController(state, group, members)

            assertEquals(readiness, controller.readAccountDevicesReadiness())
            val generation = state.runtimeGeneration
            beforeReply = { replaceConversationTestRuntimeOwner(state) }
            assertNull(controller.readAccountDevicesReadiness())
            assertEquals(generation + 1, state.runtimeGeneration)
        }

    /** Supplies a readiness answer through the real suspend bridge without starting relays. */
    private fun readinessRuntime(read: () -> AccountDevicesReadinessFfi): MarmotInterface {
        val api = MarmotInterface::class.java
        return Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, _ ->
            check(method.name == "accountDevicesActivation") { "Unexpected runtime call ${method.name}" }
            read()
        } as MarmotInterface
    }
}

/** Applies the existing runtime-replacement publication fence without wiping test data. */
internal fun replaceConversationTestRuntimeOwner(appState: WhiteNoiseAppState) {
    val state =
        DestructiveAccountWipeRuntimeState(
            activeAccountRef = appState.activeAccountRef,
            activeConversationAccountRef = null,
            activeConversationGroupIdHex = null,
            runtimeGeneration = appState.runtimeGeneration + 1,
        )
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
        .apply { isAccessible = true }
        .invoke(appState, state)
}
