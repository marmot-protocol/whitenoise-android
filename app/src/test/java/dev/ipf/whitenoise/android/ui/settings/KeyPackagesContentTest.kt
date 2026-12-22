package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class KeyPackagesContentTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** Local-only material is listed apart from published packages and offers no relay deletion. */
    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun retainedLocalMaterialIsNotPresentedAsPublishedOrDeletable() {
        val published =
            keyPackage(
                keyPackageId = "stable-package-slot",
                keyPackageRefHex = "34".repeat(32),
                eventIdHex = "ab".repeat(32),
                relay = true,
            )
        val retained =
            keyPackage(
                keyPackageId = "stable-package-slot",
                keyPackageRefHex = "56".repeat(32),
                eventIdHex = "",
                relay = false,
            )
        var deleteTarget: AccountKeyPackageFfi? = null
        render(listOf(retained, published), onDelete = { deleteTarget = it })
        composeRule.onAllNodesWithText(IdentityFormatter.short(published.keyPackageId)).assertCountEquals(2)
        composeRule.onNodeWithTag("key_packages.retained.${retained.keyPackageRefHex}").assertExists()
        composeRule.onNodeWithText(IdentityFormatter.short(published.keyPackageRefHex)).assertExists()
        composeRule.onNodeWithText(IdentityFormatter.short(retained.keyPackageRefHex)).assertDoesNotExist()
        composeRule.onAllNodesWithContentDescription(app.getString(R.string.delete_key_package)).assertCountEquals(1)
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.delete_key_package))
            .performScrollTo()
            .performClick()
        composeRule.runOnIdle { assertSame(published, deleteTarget) }
    }

    @Test fun retainedOnlyInventoryIsDistinguishedFromAnEmptyInventory() {
        val retained = keyPackage(keyPackageId = "retained-package-slot", eventIdHex = "", relay = false)
        render(listOf(retained))
        composeRule.onNodeWithText(app.getString(R.string.developer_retained)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.no_key_packages_found)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.no_key_packages_found_help)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.retained_key_packages_not_published_help)).assertExists()
        composeRule.onAllNodesWithContentDescription(app.getString(R.string.delete_key_package)).assertCountEquals(0)
    }

    @Test fun relayRecordWithoutEventIdIsPresentedButNotDeletable() {
        assertMalformedEventIdIsPresentedButNotDeletable("")
    }

    @Test fun relayRecordWithNonHexEventIdIsPresentedButNotDeletable() {
        assertMalformedEventIdIsPresentedButNotDeletable("gg".repeat(32))
    }

    @Test fun relayRecordWithShortEventIdIsPresentedButNotDeletable() {
        assertMalformedEventIdIsPresentedButNotDeletable("ab".repeat(31))
    }

    @Test fun relayRecordWithLongEventIdIsPresentedButNotDeletable() {
        assertMalformedEventIdIsPresentedButNotDeletable("ab".repeat(33))
    }

    private fun assertMalformedEventIdIsPresentedButNotDeletable(eventIdHex: String) {
        val valid = keyPackage(keyPackageId = "valid-relay-package", eventIdHex = "ef".repeat(32), relay = true)
        val malformed = keyPackage(keyPackageId = "malformed-relay-package", eventIdHex = eventIdHex, relay = true)
        var deleteTarget: AccountKeyPackageFfi? = null
        render(listOf(malformed, valid), onDelete = { deleteTarget = it })
        composeRule.onNodeWithText(IdentityFormatter.short(malformed.keyPackageId)).assertExists()
        composeRule.onAllNodesWithContentDescription(app.getString(R.string.delete_key_package)).assertCountEquals(1)
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.delete_key_package))
            .performScrollTo()
            .performClick()
        composeRule.runOnIdle { assertSame(valid, deleteTarget) }
    }

    /** Mutation busy state disables publication and every valid package deletion target. */
    @Test fun workingInventoryDisablesAllMutations() {
        val target = keyPackage("published-slot", eventIdHex = "ab".repeat(32), relay = true)
        render(listOf(target), working = true)
        composeRule.onNodeWithText(app.getString(R.string.republish)).assertIsNotEnabled()
        composeRule.onNodeWithTag("key_packages.publish").assertIsNotEnabled()
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.delete_key_package))
            .performScrollTo()
            .assertIsNotEnabled()
    }

    /** Revealing Publish new from search highlights it without publishing until it is tapped. */
    @Test fun publishSearchRevealDoesNotPublishUntilExplicitClick() {
        var calls = 0
        render(emptyList(), searchTarget = "KeyPackages.publish_new", onAction = { calls++ })
        composeRule.runOnIdle { assertEquals(0, calls) }
        composeRule.onNodeWithTag("key_packages.publish").performClick()
        composeRule.runOnIdle { assertEquals(1, calls) }
    }

    /** Revealing the top-bar refresh icon from search keeps it disabled while work runs and never refreshes. */
    @Test fun refreshSearchRevealPreservesWorkingDisabledState() {
        var calls = 0
        render(emptyList(), working = true, searchTarget = "KeyPackages.refresh", onAction = { calls++ })
        composeRule.onNodeWithContentDescription(app.getString(R.string.refresh)).assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(0, calls) }
    }

    @Test fun republishSearchRevealDoesNotRepublishUntilExplicitClick() {
        var calls = 0
        render(emptyList(), searchTarget = "KeyPackages.republish", onAction = { calls++ })
        composeRule.runOnIdle { assertEquals(0, calls) }
        composeRule.onNodeWithText(app.getString(R.string.republish)).performClick()
        composeRule.runOnIdle { assertEquals(1, calls) }
    }

    /** Only a published, account-backed quantum-safe slot reads as ready, every other case says why not. */
    @Test fun deviceReadinessNeverClaimsMoreThanTheStatusProves() {
        val ready = DeviceSecurityReadOutcome(deviceStatus(slot()), failed = false)
        val missing = DeviceSecurityReadOutcome(status = null, failed = false)
        val failed = DeviceSecurityReadOutcome(status = null, failed = true)
        val cases =
            listOf(
                Triple(null, true, KeyPackageDeviceReadiness.Checking),
                Triple(null, false, KeyPackageDeviceReadiness.Checking),
                Triple(failed, true, KeyPackageDeviceReadiness.Checking),
                Triple(failed, false, KeyPackageDeviceReadiness.Failed),
                Triple(missing, false, KeyPackageDeviceReadiness.Unavailable),
                Triple(ready, false, KeyPackageDeviceReadiness.Ready),
                Triple(ready, true, KeyPackageDeviceReadiness.Ready),
            ) +
                listOf(
                    deviceStatus(),
                    deviceStatus(slot(published = false)),
                    deviceStatus(slot(accountKey = null)),
                    deviceStatus(slot(ciphersuite = 0x0001u)),
                ).map { status ->
                    val read = DeviceSecurityReadOutcome(status, failed = false)
                    Triple(read, false, KeyPackageDeviceReadiness.NotPublished)
                }
        cases.forEach { (read, loading, expected) ->
            assertEquals("$read loading=$loading", expected, keyPackageDeviceReadiness(read, loading))
        }
    }

    /** The device's answer comes before the publishing actions, and screen readers get it as one announced node. */
    @Test fun deviceReadinessLeadsAndPublishingStaysReachable() {
        var actions = 0
        render(
            packages = listOf(keyPackage("other-slot", eventIdHex = "ab".repeat(32), relay = true)),
            deviceStatus = DeviceSecurityReadOutcome(deviceStatus(slot()), failed = false),
            onAction = { actions++ },
        )
        val readiness = composeRule.onNodeWithTag("key_packages.device_readiness")
        readiness
            .assert(hasText(app.getString(R.string.quantum_safe_ready)))
            .assert(hasText(app.getString(R.string.key_package_device_ready_detail)))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.onNodeWithText(app.getString(R.string.key_package_device_help)).assertExists()
        val republish = composeRule.onNodeWithText(app.getString(R.string.republish))
        assertTrue(readiness.getBoundsInRoot().top < republish.getBoundsInRoot().top)
        republish.performClick()
        composeRule.onNodeWithTag("key_packages.publish").performClick()
        composeRule.runOnIdle { assertEquals(2, actions) }
        composeRule.onNodeWithText(app.getString(R.string.key_package_other_relay)).assertExists()
        composeRule.onNodeWithContentDescription(app.getString(R.string.delete_key_package)).assertExists()
    }

    /** An account still being set up is not active, so nothing is read and the page must not claim to be checking. */
    @Test fun deviceReadinessIsUnavailableWithoutAnActiveAccount() {
        val appState = UiOtherFixtures.appState(app, activeAccountRef = null)
        composeRule.setUiOtherContent {
            Surface { KeyPackagesScreen(appState, onBack = {}, loadKeyPackages = { error("nothing to load") }) }
        }
        composeRule
            .onNodeWithTag("key_packages.device_readiness")
            .assert(hasText(app.getString(R.string.key_package_device_unavailable)))
        composeRule.onNodeWithText(app.getString(R.string.key_package_device_checking)).assertDoesNotExist()
    }

    /** One device status holding [slots]. */
    private fun deviceStatus(vararg slots: KeyPackageSlotStatusFfi) =
        DeviceSecurityStatusFfi(
            deviceGroup = null,
            accountPqKeyHashHex = "ee".repeat(32),
            keyPackageSlots = slots.toList(),
        )

    /** A published quantum-safe slot unless a case takes one of its proofs away. */
    private fun slot(
        ciphersuite: UShort = 0x0020u,
        published: Boolean = true,
        accountKey: String? = "ee".repeat(32),
    ) = KeyPackageSlotStatusFfi(
        ciphersuite = ciphersuite,
        primary = false,
        slotIdHex = "11".repeat(16),
        published = published,
        eventIdHex = "cd".repeat(32),
        publishedAt = 1_700_000_000uL,
        replacementPending = false,
        accountPqKeyHashHex = accountKey,
    )

    /** Composes the surface under test with the given fixture. */
    private fun render(
        packages: List<AccountKeyPackageFfi>,
        onDelete: (AccountKeyPackageFfi) -> Unit = {},
        working: Boolean = false,
        searchTarget: String? = null,
        deviceStatus: DeviceSecurityReadOutcome? = null,
        onAction: () -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            Surface {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides settingsSearchCatalog().find { it.id == searchTarget },
                ) {
                    KeyPackagesContent(
                        state =
                            keyPackagesState(
                                hasActiveAccount = true,
                                loaded = true,
                                loading = false,
                                working = working,
                                packageCount = packages.count { it.relay },
                            ),
                        packages = packages,
                        onBack = {},
                        onRefresh = onAction,
                        onRepublish = onAction,
                        onPublishNew = onAction,
                        onDelete = onDelete,
                        deviceStatus = deviceStatus,
                    )
                }
            }
        }
    }

    private fun keyPackage(
        keyPackageId: String,
        keyPackageRefHex: String = "34".repeat(32),
        eventIdHex: String,
        relay: Boolean,
    ) = AccountKeyPackageFfi(
        accountRef = "account",
        accountIdHex = "12".repeat(32),
        keyPackageId = keyPackageId,
        keyPackageRefHex = keyPackageRefHex,
        eventIdHex = eventIdHex,
        publishedAt = 1_700_000_000uL,
        keyPackageBytes = 128uL,
        sourceRelays = if (relay) listOf("wss://relay.example") else emptyList(),
        local = true,
        relay = relay,
    )
}
