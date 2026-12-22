package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h800dp-mdpi")
class KeyPackagesDeletionFlowTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Drives confirmation through acknowledgement and verifies the refreshed inventory removes the event. */
    @Test fun acknowledgedDeletionReloadsAndRemovesRelayRecord() {
        val target = relayPackage()
        var inventory = listOf(target)
        val loads = AtomicInteger()
        var deletedEvent: String? = null
        var deletedRelays: List<String>? = null
        render(
            load = {
                loads.incrementAndGet()
                inventory
            },
            delete = { accountRef, eventIdHex, sourceRelays ->
                assertEquals(ACCOUNT_REF, accountRef)
                deletedEvent = eventIdHex
                deletedRelays = sourceRelays
                inventory = emptyList()
                true
            },
        )
        waitForLoads(1, loads)
        confirmDeletion()
        waitForLoads(2, loads)
        composeRule.onNodeWithText(IdentityFormatter.short(target.keyPackageId)).assertDoesNotExist()
        assertEquals(target.eventIdHex, deletedEvent)
        assertEquals(target.sourceRelays, deletedRelays)
    }

    /** Keeps the existing inventory when deletion is cancelled before acknowledgement. */
    @Test fun cancelledDeletionDoesNotReportSuccessOrReloadStaleInventory() {
        val target = relayPackage()
        val loads = AtomicInteger()
        render(
            load = {
                loads.incrementAndGet()
                listOf(target)
            },
            delete = { _, _, _ -> throw CancellationException("cancel deletion") },
        )
        waitForLoads(1, loads)
        confirmDeletion()
        composeRule.onNodeWithText(IdentityFormatter.short(target.keyPackageId)).assertExists()
        assertEquals(1, loads.get())
    }

    /** An explicit network failure leaves the already rendered local inventory intact. */
    @Test fun refreshFailurePreservesLocalInventoryAndShowsAnErrorState() {
        val target = relayPackage()
        val loads = AtomicInteger()
        render(
            load = { refresh ->
                loads.incrementAndGet()
                if (refresh) error("relay unavailable") else listOf(target)
            },
            delete = { _, _, _ -> false },
        )
        waitForLoads(1, loads)
        composeRule.onNodeWithContentDescription(context.getString(R.string.refresh)).performClick()
        waitForLoads(2, loads)
        composeRule.onNodeWithText(IdentityFormatter.short(target.keyPackageId)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.key_packages_refresh_failed_preserved)).assertExists()
    }

    /** A relay-history failure cannot discard inventory fetched earlier in the same refresh. */
    @Test fun relayHistoryFailureKeepsTheNewInventory() {
        val initial = relayPackage()
        val refreshed = initial.copy(keyPackageId = "refreshed-key-package", keyPackageRefHex = "56".repeat(32))
        var inventory = listOf(initial)
        var failRelayHistory = false
        render(
            load = { inventory },
            loadRelayEvents = {
                if (failRelayHistory) error("relay history unavailable")
                emptyList()
            },
            delete = { _, _, _ -> false },
        )
        composeRule.onNodeWithText(IdentityFormatter.short(initial.keyPackageId)).assertExists()
        inventory = listOf(refreshed)
        failRelayHistory = true
        composeRule.onNodeWithContentDescription(context.getString(R.string.refresh)).performClick()
        composeRule.onNodeWithText(IdentityFormatter.short(refreshed.keyPackageId)).assertExists()
        composeRule.onNodeWithText(IdentityFormatter.short(initial.keyPackageId)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.key_packages_refresh_failed_preserved)).assertExists()
    }

    /** Current-device slot cards retain validated deletion controls when `deviceSecurityStatus` loads. */
    @Test fun currentSlotCardRetainsDeletionControlWhenSecurityStatusLoads() {
        val target = relayPackage()
        var deletedEventId: String? = null
        val status =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ee".repeat(32),
                keyPackageSlots =
                    listOf(
                        KeyPackageSlotStatusFfi(
                            ciphersuite = 0x0020u,
                            primary = false,
                            slotIdHex = target.keyPackageId,
                            published = true,
                            eventIdHex = target.eventIdHex,
                            publishedAt = target.publishedAt,
                            replacementPending = false,
                            accountPqKeyHashHex = "ee".repeat(32),
                        ),
                    ),
            )
        render(
            load = { listOf(target) },
            delete = { _, eventId, _ ->
                deletedEventId = eventId
                true
            },
            loadDeviceSecurityStatus = { status },
        )
        composeRule.onNodeWithTag("key_packages.slot.0020").assertExists()
        confirmDeletion()
        composeRule.runOnIdle { assertEquals(target.eventIdHex, deletedEventId) }
    }

    /** A failed security-status refresh clears stale slot cards and surfaces the partial-refresh notice. */
    @Test fun failedSecurityStatusRefreshClearsStaleSlotsAndShowsPartialRefreshError() {
        val initial = relayPackage()
        val rotated = initial.copy(eventIdHex = "ef".repeat(32), keyPackageRefHex = "56".repeat(32))
        var inventory = listOf(initial)
        var failStatus = false
        val initialStatus =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ee".repeat(32),
                keyPackageSlots =
                    listOf(
                        KeyPackageSlotStatusFfi(
                            ciphersuite = 0x0020u,
                            primary = false,
                            slotIdHex = initial.keyPackageId,
                            published = true,
                            eventIdHex = initial.eventIdHex,
                            publishedAt = initial.publishedAt,
                            replacementPending = false,
                            accountPqKeyHashHex = "ee".repeat(32),
                        ),
                    ),
            )
        render(
            load = { inventory },
            delete = { _, _, _ -> false },
            loadDeviceSecurityStatus = {
                if (failStatus) error("device security status unavailable")
                initialStatus
            },
        )
        composeRule.onNodeWithTag("key_packages.slot.0020").assertExists()
        inventory = listOf(rotated)
        failStatus = true
        composeRule.onNodeWithContentDescription(context.getString(R.string.refresh)).performClick()
        composeRule.onNodeWithTag("key_packages.slot.0020").assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.key_package_device_failed)).assertExists()
        composeRule.onNodeWithText(IdentityFormatter.short(rotated.eventIdHex)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.key_packages_refresh_failed_preserved)).assertExists()
    }

    /** Renders the production account-scoped screen with controllable MDK load and delete boundaries. */
    private fun render(
        load: suspend (Boolean) -> List<AccountKeyPackageFfi>,
        delete: suspend (String, String, List<String>) -> Boolean,
        loadRelayEvents: suspend (Boolean) -> List<AccountKeyPackageRelayEventFfi> = { emptyList() },
        loadDeviceSecurityStatus: suspend () -> DeviceSecurityStatusFfi? = { null },
    ) {
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                draftStore = DraftStore.forContext(context),
            )
        composeRule.setUiOtherContent {
            Surface {
                KeyPackagesScreen(
                    appState = appState,
                    onBack = {},
                    loadKeyPackages = { refresh ->
                        load(refresh).map { record ->
                            AccountKeyPackageInventoryEntryFfi(record, AccountKeyPackageLocalStateFfi.CURRENT)
                        }
                    },
                    deleteKeyPackage = delete,
                    loadRelayEvents = loadRelayEvents,
                    loadDeviceSecurityStatus = loadDeviceSecurityStatus,
                )
            }
        }
    }

    /** Opens the selected package's confirmation and accepts the destructive action. */
    private fun confirmDeletion() {
        val delete = context.getString(R.string.delete_key_package)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(delete))
        composeRule.onNodeWithContentDescription(delete).performClick()
        composeRule.onNodeWithText(context.getString(R.string.delete)).performClick()
    }

    /** Waits for the injected inventory read without depending on a fixed coroutine delay. */
    private fun waitForLoads(
        expected: Int,
        loadCount: AtomicInteger,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) { expected <= loadCount.get() }
    }

    /** Supplies the signed-in owner used by both inventory and deletion callbacks. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, "12".repeat(32))

    /** Models a relay-discovered package whose provenance is bound by the screen's account generation. */
    private fun relayPackage() =
        AccountKeyPackageFfi(
            // Relay-fetched inventory has protocol provenance but no local
            // account label; the screen binds it to the account generation
            // that loaded the inventory.
            accountRef = null,
            accountIdHex = "12".repeat(32),
            keyPackageId = "published-key-package",
            keyPackageRefHex = "34".repeat(32),
            eventIdHex = "ab".repeat(32),
            publishedAt = 1_700_000_000uL,
            keyPackageBytes = 128uL,
            sourceRelays = listOf("wss://relay.external.example"),
            local = true,
            relay = true,
        )

    private companion object {
        const val ACCOUNT_REF = "personal"
    }
}
