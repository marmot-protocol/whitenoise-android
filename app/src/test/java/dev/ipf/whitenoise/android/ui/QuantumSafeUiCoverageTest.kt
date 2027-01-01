package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_FACT_TAG
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_STATUS_TAG
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatusSection
import dev.ipf.whitenoise.android.ui.group.GroupMlsDiagnosticsPanel
import dev.ipf.whitenoise.android.ui.group.GroupMlsRead
import dev.ipf.whitenoise.android.ui.group.MLS_REQUIRED_COMPONENTS_TAG
import dev.ipf.whitenoise.android.ui.group.rememberGroupMlsRead
import dev.ipf.whitenoise.android.ui.settings.DeviceSecurityReadOutcome
import dev.ipf.whitenoise.android.ui.settings.KeyPackagesContent
import dev.ipf.whitenoise.android.ui.settings.QuantumSafeReadyFooter
import dev.ipf.whitenoise.android.ui.settings.SETTINGS_QUANTUM_READY_FOOTER_TAG
import dev.ipf.whitenoise.android.ui.settings.keyPackagesState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class QuantumSafeUiCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Losing readiness removes the footer and dismisses its explanation until opened again. */
    @Test fun settingsQuantumFooterShowsOnlyWhenReadyAndDismissesIfReadinessDrops() {
        var ready by mutableStateOf(false)
        composeRule.setUiOtherContent {
            Surface {
                QuantumSafeReadyFooter(ready)
            }
        }
        composeRule.onNodeWithTag(SETTINGS_QUANTUM_READY_FOOTER_TAG).assertDoesNotExist()

        ready = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_QUANTUM_READY_FOOTER_TAG).assertIsDisplayed().performClick()
        composeRule.onNodeWithText(app.getString(R.string.quantum_safe_ready_details)).assertIsDisplayed()

        ready = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_QUANTUM_READY_FOOTER_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.quantum_safe_ready_details)).assertDoesNotExist()

        ready = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_QUANTUM_READY_FOOTER_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.quantum_safe_ready_details)).assertDoesNotExist()
    }

    /** A read device status lists its current slots first and labels a previous key further down. */
    @Test fun keyPackagesShowsCurrentDeviceSlotsAndPreviousKeyLabelWhenSecurityStatusPresent() {
        val pqEvent = "aa".repeat(32)
        val fixture = keyPackageFixture(pqEvent = pqEvent)
        composeRule.setUiOtherContent {
            Surface {
                KeyPackagesContent(
                    state =
                        keyPackagesState(
                            hasActiveAccount = true,
                            loaded = true,
                            loading = false,
                            working = false,
                            packageCount = fixture.inventory.size,
                        ),
                    packages = fixture.inventory.map { it.record },
                    inventory = fixture.inventory,
                    relayEvents = fixture.relayHistory,
                    deviceStatus = DeviceSecurityReadOutcome(fixture.status, failed = false),
                    onBack = {},
                    onRefresh = {},
                    onRepublish = {},
                    onPublishNew = {},
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithText(app.getString(R.string.key_package_current_slots)).assertIsDisplayed()
        composeRule.onNodeWithTag("key_packages.slot.0020").assertExists()
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasTestTag("key_packages.slot.0001"))
        composeRule.onNodeWithTag("key_packages.slot.0001").assertExists()
        composeRule.onNodeWithTag("key_packages.published.$pqEvent").assertDoesNotExist()
        composeRule.onAllNodesWithText(app.getString(R.string.key_package_local_state_current))[0].assertExists()
        composeRule.onNodeWithText(app.getString(R.string.developer_delete_package)).assertDoesNotExist()
        composeRule.onNodeWithTag("key_packages.slot.0020.more").performClick()
        composeRule.onNodeWithText(app.getString(R.string.developer_delete_package)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.developer_delete_package)).performClick()
        val previousKeyLabel = app.getString(R.string.key_package_previous_key)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(previousKeyLabel, substring = true))
        composeRule.onNodeWithText(previousKeyLabel, substring = true).assertIsDisplayed()
    }

    private data class KeyPackageFixture(
        val status: DeviceSecurityStatusFfi,
        val inventory: List<AccountKeyPackageInventoryEntryFfi>,
        val relayHistory: List<AccountKeyPackageRelayEventFfi>,
    )

    private fun keyPackageFixture(pqEvent: String): KeyPackageFixture {
        val status = keyPackageSecurityStatus(pqEvent = pqEvent, classicalEvent = "bb".repeat(32))
        val currentPq =
            AccountKeyPackageInventoryEntryFfi(
                record =
                    AccountKeyPackageFfi(
                        accountRef = "acct",
                        accountIdHex = "12".repeat(32),
                        keyPackageId = "slot-pq",
                        keyPackageRefHex = "34".repeat(32),
                        eventIdHex = pqEvent,
                        publishedAt = 1_700_000_100uL,
                        keyPackageBytes = 2400uL,
                        sourceRelays = listOf("wss://relay.example"),
                        local = true,
                        relay = true,
                    ),
                localState = AccountKeyPackageLocalStateFfi.CURRENT,
            )
        val relayHistory =
            listOf(
                AccountKeyPackageRelayEventFfi(
                    accountIdHex = "12".repeat(32),
                    keyPackageId = "slot-pq",
                    keyPackageRefHex = "34".repeat(32),
                    eventIdHex = pqEvent,
                    createdAt = 1_700_000_100uL,
                    keyPackageBytes = 2400uL,
                    sourceRelays = listOf("wss://relay.example"),
                    isCurrent = true,
                ),
                AccountKeyPackageRelayEventFfi(
                    accountIdHex = "12".repeat(32),
                    keyPackageId = "slot-pq",
                    keyPackageRefHex = "56".repeat(32),
                    eventIdHex = "cc".repeat(32),
                    createdAt = 1_699_000_000uL,
                    keyPackageBytes = 2400uL,
                    sourceRelays = listOf("wss://relay.example"),
                    isCurrent = false,
                ),
            )
        return KeyPackageFixture(status, listOf(currentPq), relayHistory)
    }

    private fun keyPackageSecurityStatus(
        pqEvent: String,
        classicalEvent: String,
    ) = DeviceSecurityStatusFfi(
        deviceGroup = null,
        accountPqKeyHashHex = "ee".repeat(32),
        keyPackageSlots =
            listOf(
                KeyPackageSlotStatusFfi(
                    ciphersuite = 0x0001u,
                    primary = true,
                    slotIdHex = "slot-classical",
                    published = true,
                    eventIdHex = classicalEvent,
                    publishedAt = 1_700_000_000uL,
                    replacementPending = false,
                    accountPqKeyHashHex = null,
                ),
                KeyPackageSlotStatusFfi(
                    ciphersuite = 0x0020u,
                    primary = false,
                    slotIdHex = "slot-pq",
                    published = true,
                    eventIdHex = pqEvent,
                    publishedAt = 1_700_000_100uL,
                    replacementPending = false,
                    accountPqKeyHashHex = "ee".repeat(32),
                ),
            ),
    )

    /** The confirmed footer shows one label, and upgrade notices retain their explanations. */
    @Test fun chatEncryptionStatusSectionShowsProvenStatesAndHidesNull() {
        var status by mutableStateOf<ChatEncryptionStatus?>(null)
        composeRule.setUiOtherContent {
            Surface {
                ChatEncryptionStatusSection(status)
            }
        }
        composeRule.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertDoesNotExist()

        ChatEncryptionStatus.entries.forEach { state ->
            status = state
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertIsDisplayed()
            composeRule.onNodeWithText(app.getString(state.titleRes)).assertIsDisplayed()
            state.subtitleRes?.let { composeRule.onNodeWithText(app.getString(it)).assertIsDisplayed() }
            if (state != ChatEncryptionStatus.QUANTUM_SAFE) {
                composeRule
                    .onNodeWithText(app.getString(R.string.chat_encryption_quantum_safe_title))
                    .assertDoesNotExist()
            }
        }
    }

    /** Required features keep readable names and exact hex IDs, including an ID this build doesn't know. */
    @Test fun mlsDiagnosticsPanelShowsReadableNamesAndHexIdsInsteadOfRawDecimals() {
        composeRule.setUiOtherContent {
            Surface {
                val state = mlsState(components = listOf(0x8010u, 0x8011u, 0x9999u))
                GroupMlsDiagnosticsPanel(GroupMlsRead(state, loading = false), GroupEncryptionStatusFfi.CLASSICAL)
            }
        }
        composeRule.onNodeWithTag(MLS_REQUIRED_COMPONENTS_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Group ReInit").assertIsDisplayed()
        composeRule.onNodeWithText("0x8010").assertIsDisplayed()
        composeRule.onNodeWithText("Identity Proof v3 (PQ)").assertIsDisplayed()
        composeRule.onNodeWithText("0x8011").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.mls_component_unknown)).assertIsDisplayed()
        composeRule.onNodeWithText("0x9999").assertIsDisplayed()
        composeRule.onNodeWithText("32784").assertDoesNotExist()
    }

    /**
     * The encryption answer comes first and is read as one item. A classical chat that requires Identity Proof v3
     * still reads as standard, and only a confirmed post-quantum status reads as quantum-safe.
     */
    @Test fun mlsPanelAnswersHowTheChatIsEncryptedBeforeTechnicalDetails() {
        var mls by mutableStateOf(GroupMlsRead())
        var encryption by mutableStateOf(GroupEncryptionStatusFfi.UNAVAILABLE)
        composeRule.setUiOtherContent {
            Surface {
                GroupMlsDiagnosticsPanel(mls, encryption)
            }
        }
        val details = composeRule.onNodeWithText(app.getString(R.string.setup_technical_details))
        val failed = composeRule.onNodeWithText(app.getString(R.string.mls_state_unavailable))
        assertEncryptionAnswer(R.string.chat_encryption_loading)
        details.assertDoesNotExist()

        mls = GroupMlsRead(mlsState(components = listOf(0x8011u)), loading = false)
        assertEncryptionAnswer(R.string.chat_encryption_status_unavailable)
        failed.assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.required_components_detail)).assertIsDisplayed()

        encryption = GroupEncryptionStatusFfi.CLASSICAL
        assertEncryptionAnswer(R.string.chat_encryption_standard)
        composeRule.onNodeWithText("Identity Proof v3 (PQ)").assertIsDisplayed()

        encryption = GroupEncryptionStatusFfi.POST_QUANTUM
        assertEncryptionAnswer(R.string.chat_encryption_quantum_safe_title)
        val answer = composeRule.onNodeWithTag(CHAT_ENCRYPTION_FACT_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(answer.bottom <= details.fetchSemanticsNode().boundsInRoot.top)

        encryption = GroupEncryptionStatusFfi.UNAVAILABLE
        mls = GroupMlsRead(state = null, loading = false)
        assertEncryptionAnswer(R.string.chat_encryption_status_unavailable)
        failed.assertIsDisplayed()
    }

    /** Asserts the label and [answer] that a screen reader hears together. */
    private fun assertEncryptionAnswer(answer: Int) {
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(CHAT_ENCRYPTION_FACT_TAG)
            .assertTextEquals(app.getString(R.string.chat_encryption), app.getString(answer))
    }

    /** Another chat, account or runtime starts from loading. A late answer for the previous one is dropped. */
    @Test fun mlsReadNeverCarriesAnAnswerToAnotherOwner() {
        val answers = List(3) { CompletableDeferred<AppGroupMlsStateFfi?>() }
        var owner by mutableStateOf(0)
        var shown = GroupMlsRead()
        composeRule.setUiOtherContent {
            shown = rememberGroupMlsRead(owner, enabled = true, revision = Unit) { answers[owner].await() }
        }

        /** Finishes the read of owner [index] with a state that names it. */
        fun answer(index: Int) {
            composeRule.runOnIdle { answers[index].complete(mlsState(groupIdHex = "chat-$index")) }
            composeRule.waitForIdle()
        }
        answer(0)
        assertEquals("chat-0", shown.state?.groupIdHex)
        composeRule.runOnIdle { owner = 1 }
        composeRule.runOnIdle { assertEquals(GroupMlsRead(), shown) }
        composeRule.runOnIdle { owner = 2 }
        answer(1)
        assertEquals(GroupMlsRead(), shown)
        answer(2)
        assertEquals("chat-2", shown.state?.groupIdHex)
    }

    /** Nothing is read until Developer mode is on, and a later revision keeps the current answer while it reads. */
    @Test fun mlsReadWaitsForDeveloperModeAndRefreshesInPlace() {
        val refreshed = CompletableDeferred<AppGroupMlsStateFfi?>()
        var enabled by mutableStateOf(false)
        var revision by mutableStateOf(0)
        var reads = 0
        var shown = GroupMlsRead()
        composeRule.setUiOtherContent {
            shown =
                rememberGroupMlsRead("chat", enabled, revision) {
                    reads++
                    if (reads == 1) mlsState() else refreshed.await()
                }
        }
        composeRule.runOnIdle { assertEquals(0, reads) }
        composeRule.runOnIdle { enabled = true }
        composeRule.runOnIdle { assertEquals(GroupMlsRead(mlsState(), loading = false), shown) }
        composeRule.runOnIdle { revision++ }
        composeRule.runOnIdle { assertEquals(2 to mlsState(), reads to shown.state) }
        composeRule.runOnIdle { refreshed.complete(null) }
        composeRule.runOnIdle { assertEquals(GroupMlsRead(state = null, loading = false), shown) }
    }

    /** An active two-member chat's MLS state with the given identity and required [components]. */
    private fun mlsState(
        groupIdHex: String = "ab".repeat(32),
        components: List<UShort> = emptyList(),
    ) = AppGroupMlsStateFfi(
        groupIdHex = groupIdHex,
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        epoch = 5uL,
        memberCount = 2u,
        unrecoverable = false,
        requiredAppComponents = components,
        disbandingEnabled = false,
        disbanding = false,
        disbandingBlockers = emptyList(),
        disbandRequest = null,
        convergenceParked = false,
        encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
    )

    @Test fun userFacingEnglishCopyUsesQuantumSafeNotPostQuantum() {
        val resRoot =
            listOf(File("app/src/main/res/values"), File("src/main/res/values"))
                .first(File::isDirectory)
        listOf("peer_key_strings.xml", "quantum_safe_strings.xml").forEach { fileName ->
            val content = File(resRoot, fileName).readText()
            assertFalse(
                "$fileName should use quantum-safe terminology instead of post-quantum",
                content.contains("post-quantum", ignoreCase = true),
            )
        }
    }
}
