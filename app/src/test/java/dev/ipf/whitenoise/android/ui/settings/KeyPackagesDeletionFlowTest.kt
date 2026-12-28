package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.deleteKeyPackageWithDependencies
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h800dp-mdpi")
class KeyPackagesDeletionFlowTest {
    @get:Rule
    val directNetworkPolicy = DirectNetworkPolicyRule()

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

    /** A refresh that began before the deletion and ends after its reload cannot bring the deleted package back. */
    @Test fun refreshOlderThanTheDeletionCannotRestoreTheDeletedPackage() {
        val target = relayPackage()
        val olderRefresh = CompletableDeferred<Unit>()
        val loads = AtomicInteger()
        val olderRefreshes = AtomicInteger()
        render(
            load = {
                when (loads.incrementAndGet()) {
                    1 -> listOf(target)
                    2 -> {
                        olderRefresh.await()
                        olderRefreshes.incrementAndGet()
                        listOf(target)
                    }
                    else -> emptyList()
                }
            },
            delete = { _, _, _ -> true },
        )
        waitForLoads(1, loads)
        composeRule.onNodeWithContentDescription(context.getString(R.string.refresh)).performClick()
        waitForLoads(2, loads)
        confirmDeletion()
        waitForLoads(3, loads)
        composeRule.onNodeWithText(IdentityFormatter.short(target.keyPackageId)).assertDoesNotExist()

        olderRefresh.complete(Unit)
        waitForLoads(1, olderRefreshes)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(IdentityFormatter.short(target.keyPackageId)).assertDoesNotExist()
        assertEquals(3, loads.get())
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
        composeRule.onNodeWithTag("key_packages.slot.0020.more").performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.delete_key_package)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.delete)).performClick()
        composeRule.runOnIdle { assertEquals(target.eventIdHex, deletedEventId) }
    }

    /** Replacing a slot's published event during refresh closes an open overflow menu instead of retargeting it. */
    @Test fun refreshRotatingSlotEventClosesOpenDeleteMenu() {
        val initial = relayPackage()
        val replacement = initial.copy(eventIdHex = "cd".repeat(32), keyPackageRefHex = "56".repeat(32))
        var inventory = listOf(initial)
        var status = slotStatusFor(initial)
        val refreshGate = CompletableDeferred<Unit>()
        val loads = AtomicInteger()
        val statusLoads = AtomicInteger()
        var deletedEventId: String? = null
        render(
            load = {
                if (loads.incrementAndGet() == 2) refreshGate.await()
                inventory
            },
            delete = { _, eventId, _ ->
                deletedEventId = eventId
                true
            },
            loadDeviceSecurityStatus = {
                if (statusLoads.incrementAndGet() == 2) refreshGate.await()
                status
            },
        )
        waitForLoads(1, loads)
        waitForLoads(1, statusLoads)
        composeRule.onNodeWithContentDescription(context.getString(R.string.refresh)).performClick()
        waitForLoads(2, loads)

        composeRule.onNodeWithTag("key_packages.slot.0020.more").performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.delete_key_package)).assertIsDisplayed()

        inventory = listOf(replacement)
        status = slotStatusFor(replacement)
        refreshGate.complete(Unit)
        val deleteDescription = context.getString(R.string.delete_key_package)
        awaitOnMain {
            composeRule.onAllNodesWithContentDescription(deleteDescription).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("key_packages.slot.0020.more").assertExists()
        composeRule.onNodeWithText(IdentityFormatter.short(replacement.eventIdHex)).assertExists()
        composeRule.onNodeWithContentDescription(deleteDescription).assertDoesNotExist()
        assertEquals(null, deletedEventId)
    }

    private fun slotStatusFor(record: AccountKeyPackageFfi) =
        DeviceSecurityStatusFfi(
            deviceGroup = null,
            accountPqKeyHashHex = "ee".repeat(32),
            keyPackageSlots =
                listOf(
                    KeyPackageSlotStatusFfi(
                        ciphersuite = 0x0020u,
                        primary = false,
                        slotIdHex = record.keyPackageId,
                        published = true,
                        eventIdHex = record.eventIdHex,
                        publishedAt = record.publishedAt,
                        replacementPending = false,
                        accountPqKeyHashHex = "ee".repeat(32),
                    ),
                ),
        )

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

    /** A deletion confirmed from the end of a long list shows and announces that it runs without scrolling back. */
    @Test fun deletionConfirmedFarDownTheListStaysVisibleWhileItRuns() {
        val packages =
            List(8) { index ->
                relayPackage().copy(
                    keyPackageId = "published-key-package-$index",
                    keyPackageRefHex = "3$index".repeat(32),
                    eventIdHex = "a$index".repeat(32),
                )
            }
        val deletion = CompletableDeferred<Boolean>()
        val started = AtomicInteger()
        render(
            load = { packages },
            delete = { _, _, _ ->
                started.incrementAndGet()
                deletion.await()
            },
        )
        composeRule.onNodeWithTag("settings.list").performTouchInput { repeat(12) { swipeUp() } }
        composeRule.onNodeWithTag("key_packages.publish").assertDoesNotExist()
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.delete_key_package))
            .onLast()
            .performClick()
        composeRule.onNodeWithText(context.getString(R.string.delete)).performClick()
        awaitOnMain { started.get() == 1 }

        composeRule.onNodeWithTag("key_packages.publish").assertDoesNotExist()
        composeRule
            .onNodeWithTag(DELETING_TAG)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))

        deletion.complete(false)
        awaitOnMain { composeRule.onAllNodesWithTag(DELETING_TAG).fetchSemanticsNodes().isEmpty() }
    }

    /** Leaving during the address lookup keeps the deletion alive, and returning shows it without a second start. */
    @Test fun leavingDuringTheAddressLookupStillSendsTheDeletionOnce() {
        val lookup = CompletableDeferred<Array<InetAddress>?>()
        val publish = CompletableDeferred<Unit>().apply { complete(Unit) }
        val visit = renderVisits(lookup, publish)
        confirmDeletion()
        awaitOnMain { visit.lookups.get() == 1 }

        visit.open.value = false
        composeRule.waitForIdle()
        visit.open.value = true
        composeRule.onNodeWithTag(DELETING_TAG).assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.delete_key_package)).assertIsNotEnabled()

        visit.open.value = false
        composeRule.waitForIdle()
        lookup.complete(arrayOf(PUBLIC_ADDRESS))
        awaitOnMain { visit.published.get() == 1 }
        assertEquals(1, visit.lookups.get())
    }

    /** Leaving during the relay publish does not cancel it, and the visit open at its end reloads from the network. */
    @Test fun leavingDuringTheRelayPublishFinishesItAndRefreshesTheReturningVisit() {
        val lookup = CompletableDeferred<Array<InetAddress>?>().apply { complete(arrayOf(PUBLIC_ADDRESS)) }
        val publish = CompletableDeferred<Unit>()
        val visit = renderVisits(lookup, publish)
        confirmDeletion()
        awaitOnMain { visit.publishing.get() == 1 }

        visit.open.value = false
        composeRule.waitForIdle()
        visit.open.value = true
        composeRule.onNodeWithTag(DELETING_TAG).assertExists()

        publish.complete(Unit)
        awaitOnMain { visit.networkLoads.get() == 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(DELETING_TAG).assertDoesNotExist()
        assertEquals(1, visit.published.get())
        assertEquals(AppText.Resource(R.string.toast_key_package_deleted), visit.appState.transientNotice?.title)
    }

    /** A deletion acknowledged while nobody watched still makes the next visit reload from the network, once. */
    @Test fun returningAfterTheDeletionEndedReloadsFromTheNetworkOnce() {
        val lookup = CompletableDeferred<Array<InetAddress>?>().apply { complete(arrayOf(PUBLIC_ADDRESS)) }
        val publish = CompletableDeferred<Unit>()
        val visit = renderVisits(lookup, publish)
        confirmDeletion()
        awaitOnMain { visit.publishing.get() == 1 }

        visit.open.value = false
        composeRule.waitForIdle()
        publish.complete(Unit)
        awaitOnMain { visit.appState.transientNotice != null }
        assertEquals(0, visit.networkLoads.get())

        repeat(2) {
            visit.open.value = true
            awaitOnMain { visit.networkLoads.get() == 1 }
            composeRule.waitForIdle()
            visit.open.value = false
            composeRule.waitForIdle()
        }
        assertEquals(1, visit.networkLoads.get())
    }

    /** A deletion that fails after the screen is gone still tells the reader, wherever they are. */
    @Test fun failureAfterLeavingIsReported() {
        val lookup = CompletableDeferred<Array<InetAddress>?>().apply { complete(arrayOf(PUBLIC_ADDRESS)) }
        val publish = CompletableDeferred<Unit>()
        val visit = renderVisits(lookup, publish)
        confirmDeletion()
        awaitOnMain { visit.publishing.get() == 1 }

        visit.open.value = false
        composeRule.waitForIdle()
        publish.completeExceptionally(IllegalStateException("no acknowledgement"))
        awaitOnMain { visit.appState.toast != null }
        assertEquals(AppText.Resource(R.string.toast_couldnt_delete_key_package), visit.appState.toast?.title)

        visit.open.value = true
        composeRule.onNodeWithTag(DELETING_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.delete_key_package)).assertIsEnabled()
    }

    /** One account's running deletion neither blocks nor refreshes another account's list. */
    @Test fun deletionStateIsKeptPerAccount() {
        val appState = appState()
        val owner = appState.keyPackageDeletionState(ACCOUNT_REF)
        val other = appState.keyPackageDeletionState("work")
        val starts = AtomicInteger()
        val pending = mutableListOf<suspend () -> Unit>()

        repeat(2) {
            owner.launch(pending::add) {
                starts.incrementAndGet()
                true
            }
        }
        assertEquals(1, pending.size)
        assertTrue(owner.running)
        assertFalse(other.running)

        runBlocking { pending.single().invoke() }
        assertEquals(1, starts.get())
        assertFalse(owner.running)
        assertEquals(1, owner.acknowledged)
        assertEquals(0, other.acknowledged)
        assertSame(owner, appState.keyPackageDeletionState(ACCOUNT_REF))
    }

    /** What a deletion held at the DNS and relay boundaries did while its screen came and went. */
    private class Visits(
        val appState: WhiteNoiseAppState,
    ) {
        val open = mutableStateOf(true)
        val lookups = AtomicInteger()
        val publishing = AtomicInteger()
        val published = AtomicInteger()
        val networkLoads = AtomicInteger()
    }

    /** Shows a screen that can be left and reopened, with the real deletion route held at [lookup] and [publish]. */
    private fun renderVisits(
        lookup: CompletableDeferred<Array<InetAddress>?>,
        publish: CompletableDeferred<Unit>,
    ): Visits {
        val visits = Visits(appState())
        composeRule.setUiOtherContent {
            Surface {
                if (visits.open.value) {
                    KeyPackagesScreen(
                        appState = visits.appState,
                        onBack = {},
                        loadKeyPackages = { refresh ->
                            if (refresh) visits.networkLoads.incrementAndGet()
                            listOf(
                                AccountKeyPackageInventoryEntryFfi(
                                    relayPackage(),
                                    AccountKeyPackageLocalStateFfi.CURRENT,
                                ),
                            )
                        },
                        deleteKeyPackage = { account, eventId, relays ->
                            visits.appState.deleteHeld(visits, account, eventId, relays, lookup, publish)
                        },
                        loadRelayEvents = { emptyList() },
                        loadDeviceSecurityStatus = { null },
                    )
                }
            }
        }
        return visits
    }

    /** Runs the production deletion route with only the DNS answer and the native publish replaced. */
    private suspend fun WhiteNoiseAppState.deleteHeld(
        visits: Visits,
        account: String,
        eventId: String,
        relays: List<String>,
        lookup: CompletableDeferred<Array<InetAddress>?>,
        publish: CompletableDeferred<Unit>,
    ): Boolean =
        deleteKeyPackageWithDependencies(
            accountRef = account,
            eventIdHex = eventId,
            sourceRelays = relays,
            classify = { endpoints ->
                endpoints.map { RelayEndpointClassificationFfi(it, it, RelayEndpointPolicyFfi.ALLOWED) }
            },
            resolve = {
                visits.lookups.incrementAndGet()
                lookup.await()
            },
            delete = { _, _, _ ->
                visits.publishing.incrementAndGet()
                publish.await()
                visits.published.incrementAndGet()
            },
        )

    /** Renders the production account-scoped screen with controllable MDK load and delete boundaries. */
    private fun render(
        load: suspend (Boolean) -> List<AccountKeyPackageFfi>,
        delete: suspend (String, String, List<String>) -> Boolean,
        loadRelayEvents: suspend (Boolean) -> List<AccountKeyPackageRelayEventFfi> = { emptyList() },
        loadDeviceSecurityStatus: suspend () -> DeviceSecurityStatusFfi? = { null },
    ) {
        val appState = appState()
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

    /** Builds the signed-in app state whose mutation scope outlives the rendered screen. */
    private fun appState() =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOf(activeAccount()),
            draftStore = DraftStore.forContext(context),
        )

    /** Opens the selected package's confirmation and accepts the destructive action. */
    private fun confirmDeletion() {
        val delete = context.getString(R.string.delete_key_package)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(delete))
        composeRule.onNodeWithContentDescription(delete).performClick()
        composeRule.onNodeWithText(context.getString(R.string.delete)).performClick()
    }

    /**
     * Waits for work of the app mutation scope, whose main-looper hops the compose clock alone never runs. State it
     * writes is applied here, because the process-wide publisher may still belong to an earlier test's looper.
     */
    private fun awaitOnMain(condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            ShadowLooper.idleMainLooper()
            Snapshot.sendApplyNotifications()
            condition()
        }
    }

    /** Waits for the injected inventory read without depending on a fixed coroutine delay. */
    private fun waitForLoads(
        expected: Int,
        loadCount: AtomicInteger,
    ) {
        awaitOnMain { expected <= loadCount.get() }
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
        const val DELETING_TAG = "key_packages.deleting"
        val PUBLIC_ADDRESS: InetAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
    }
}
