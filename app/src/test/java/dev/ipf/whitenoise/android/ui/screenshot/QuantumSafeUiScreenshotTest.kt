package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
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
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatusSection
import dev.ipf.whitenoise.android.ui.group.GroupMlsDiagnosticsPanel
import dev.ipf.whitenoise.android.ui.group.GroupMlsRead
import dev.ipf.whitenoise.android.ui.settings.DeviceSecurityReadOutcome
import dev.ipf.whitenoise.android.ui.settings.KEY_PACKAGES_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.KeyPackagesContent
import dev.ipf.whitenoise.android.ui.settings.SETTINGS_HOME_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeAccount
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeContent
import dev.ipf.whitenoise.android.ui.settings.keyPackagesState
import dev.ipf.whitenoise.android.ui.settings.settingsHomeState
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class QuantumSafeUiScreenshotTest : ShotsComposeTest() {
    @get:Rule val clockRule = ShotsClockRule()

    @Test fun settingsQuantumReadyLight() {
        captureSettings("quantum_safe_settings_ready_light", ShotsLook.Light)
    }

    @Test fun settingsQuantumReadyAmoled() {
        captureSettings("quantum_safe_settings_ready_amoled", ShotsLook.Amoled)
    }

    @Test fun settingsQuantumReadyRtlLargeFont() {
        captureSettings("quantum_safe_settings_ready_rtl_large_font", ShotsLook.DarkLargeRtl)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
    fun keyPackagesQuantumSlotsLight() {
        captureKeyPackages("quantum_safe_key_packages_slots_light", ShotsLook.Light)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
    fun keyPackagesQuantumSlotsAmoled() {
        captureKeyPackages("quantum_safe_key_packages_slots_amoled", ShotsLook.Amoled)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
    fun chatEncryptionAndMlsComponentsLight() {
        captureChatEncryption("quantum_safe_chat_encryption_status_light", ShotsLook.Light)
    }

    /** Every status and an upgraded chat's whole panel, right to left at double text size. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1800dp-mdpi")
    fun chatEncryptionAndMlsComponentsDarkLargeRtl() {
        captureChatEncryption("quantum_safe_chat_encryption_status_dark_rtl_large", ShotsLook.DarkLargeRtl)
    }

    /** The panel while reading, for a chat whose encryption isn't confirmed, and after a failed read. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
    fun mlsPanelUnconfirmedAmoled() {
        captureUnconfirmedPanels("quantum_safe_mls_panel_unconfirmed_amoled", ShotsLook.Amoled)
    }

    /** The same states right to left at double text size, where each answer keeps whole words. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1400dp-mdpi")
    fun mlsPanelUnconfirmedDarkLargeRtl() {
        captureUnconfirmedPanels("quantum_safe_mls_panel_unconfirmed_dark_rtl_large", ShotsLook.DarkLargeRtl)
    }

    /** Captures the Settings profile header and its share controls. */
    private fun captureSettings(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            SettingsHomeContent(
                state =
                    settingsHomeState(
                        hasActiveAccount = true,
                        selfUpdateEnabled = false,
                        updateAvailable = false,
                    ),
                account =
                    SettingsHomeAccount(
                        title = "Alice",
                        subtitle = "npub1alice...q9x2",
                        seed = "aa".repeat(32),
                        pictureUrl = null,
                        npub = "npub1" + "q".repeat(58),
                    ),
                profileCount = 1,
                appUpdateInfo = AppUpdateInfo("2026.12.15", null, null, null, null),
                versionName = "2026.12.15",
                onBack = {},
                onOpenShareConnect = {},
                onAddProfile = {},
                onSwitchProfile = {},
                onOpenDetail = {},
                onAppUpdateAction = {},
            )
        }
        composeRule.onNodeWithTag(SETTINGS_HOME_CONTENT_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Records Key packages for a device whose status holds a quantum-safe and a classical slot. */
    private fun captureKeyPackages(
        name: String,
        look: ShotsLook,
    ) {
        val status = keyPackagesStatusFixture()
        val inventory = keyPackagesInventoryFixture()
        val relayEvents = keyPackagesRelayHistoryFixture()
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            KeyPackagesContent(
                state =
                    keyPackagesState(
                        hasActiveAccount = true,
                        loaded = true,
                        loading = false,
                        working = false,
                        packageCount = inventory.size,
                    ),
                packages = inventory.map { it.record },
                inventory = inventory,
                relayEvents = relayEvents,
                deviceStatus = DeviceSecurityReadOutcome(status, failed = false),
                onBack = {},
                onRefresh = {},
                onRepublish = {},
                onPublishNew = {},
                onDelete = {},
            )
        }
        composeRule.onNodeWithTag(KEY_PACKAGES_CONTENT_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun keyPackagesStatusFixture() =
        DeviceSecurityStatusFfi(
            deviceGroup = null,
            accountPqKeyHashHex = "ee".repeat(32),
            keyPackageSlots =
                listOf(
                    KeyPackageSlotStatusFfi(
                        ciphersuite = 0x0001u,
                        primary = true,
                        slotIdHex = "11".repeat(16),
                        published = true,
                        eventIdHex = "bb".repeat(32),
                        publishedAt = 1_700_000_000uL,
                        replacementPending = false,
                        accountPqKeyHashHex = null,
                    ),
                    KeyPackageSlotStatusFfi(
                        ciphersuite = 0x0020u,
                        primary = false,
                        slotIdHex = "22".repeat(16),
                        published = true,
                        eventIdHex = "aa".repeat(32),
                        publishedAt = 1_700_000_100uL,
                        replacementPending = false,
                        accountPqKeyHashHex = "ee".repeat(32),
                    ),
                ),
        )

    private fun keyPackagesInventoryFixture() =
        listOf(
            AccountKeyPackageInventoryEntryFfi(
                record =
                    AccountKeyPackageFfi(
                        accountRef = "acct",
                        accountIdHex = "12".repeat(32),
                        keyPackageId = "22".repeat(16),
                        keyPackageRefHex = "34".repeat(32),
                        eventIdHex = "aa".repeat(32),
                        publishedAt = 1_700_000_100uL,
                        keyPackageBytes = 2400uL,
                        sourceRelays = listOf("wss://relay.example"),
                        local = true,
                        relay = true,
                    ),
                localState = AccountKeyPackageLocalStateFfi.CURRENT,
            ),
            AccountKeyPackageInventoryEntryFfi(
                record =
                    AccountKeyPackageFfi(
                        accountRef = "acct",
                        accountIdHex = "12".repeat(32),
                        keyPackageId = "11".repeat(16),
                        keyPackageRefHex = "45".repeat(32),
                        eventIdHex = "bb".repeat(32),
                        publishedAt = 1_700_000_000uL,
                        keyPackageBytes = 512uL,
                        sourceRelays = listOf("wss://relay.example"),
                        local = true,
                        relay = true,
                    ),
                localState = AccountKeyPackageLocalStateFfi.CURRENT,
            ),
        )

    private fun keyPackagesRelayHistoryFixture() =
        listOf(
            AccountKeyPackageRelayEventFfi(
                accountIdHex = "12".repeat(32),
                keyPackageId = "22".repeat(16),
                keyPackageRefHex = "34".repeat(32),
                eventIdHex = "aa".repeat(32),
                createdAt = 1_700_000_100uL,
                keyPackageBytes = 2400uL,
                sourceRelays = listOf("wss://relay.example"),
                isCurrent = true,
            ),
            AccountKeyPackageRelayEventFfi(
                accountIdHex = "12".repeat(32),
                keyPackageId = "11".repeat(16),
                keyPackageRefHex = "56".repeat(32),
                eventIdHex = "cc".repeat(32),
                createdAt = 1_699_000_000uL,
                keyPackageBytes = 512uL,
                sourceRelays = listOf("wss://relay.example"),
                isCurrent = false,
            ),
        )

    /** Records the MLS panel's loading, standard and failed states in one sheet. */
    private fun captureUnconfirmedPanels(
        name: String,
        look: ShotsLook,
    ) {
        val classical = mlsState(listOf(0x8001u, 0x8009u, 0x8011u, 0x9999u))
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().padding(bottom = 16.dp).testTag("mls_panel_unconfirmed")) {
                GroupMlsDiagnosticsPanel(GroupMlsRead(), GroupEncryptionStatusFfi.UNAVAILABLE)
                GroupMlsDiagnosticsPanel(GroupMlsRead(classical, loading = false), GroupEncryptionStatusFfi.CLASSICAL)
                GroupMlsDiagnosticsPanel(
                    GroupMlsRead(state = null, loading = false),
                    GroupEncryptionStatusFfi.UNAVAILABLE,
                )
            }
        }
        composeRule.onNodeWithTag("mls_panel_unconfirmed").captureRoboImage("src/test/snapshots/$name.png")
    }

    /** MLS state of an active four-member chat that requires [components]. */
    private fun mlsState(components: List<UShort>) =
        AppGroupMlsStateFfi(
            groupIdHex = "ab".repeat(32),
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
            epoch = 7uL,
            memberCount = 4u,
            unrecoverable = false,
            requiredAppComponents = components,
            disbandingEnabled = false,
            disbanding = false,
            disbandingBlockers = emptyList(),
            disbandRequest = null,
            convergenceParked = false,
            encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
        )

    /** Records every Chat Info status above the Developer tools panel of an upgraded chat. */
    private fun captureChatEncryption(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            ChatEncryptionPreviewSheet()
        }
        composeRule
            .onNodeWithTag("quantum_safe_chat_encryption_preview")
            .captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Every Chat Info status, then the Developer tools panel of an upgraded chat. */
    @Composable
    @Suppress("FunctionNaming")
    private fun ChatEncryptionPreviewSheet() {
        val mlsState = mlsState(listOf(0x8001u, 0x8010u, 0x8011u, 0x8014u))
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp)
                    .testTag("quantum_safe_chat_encryption_preview"),
        ) {
            ChatEncryptionStatusSection(ChatEncryptionStatus.QUANTUM_SAFE)
            ChatEncryptionStatusSection(ChatEncryptionStatus.UPGRADING)
            ChatEncryptionStatusSection(ChatEncryptionStatus.UPGRADED_NOT_RECEIVED)
            ChatEncryptionStatusSection(ChatEncryptionStatus.UPGRADED_DISMISSED)
            GroupMlsDiagnosticsPanel(GroupMlsRead(mlsState, loading = false), GroupEncryptionStatusFfi.POST_QUANTUM)
        }
    }
}
