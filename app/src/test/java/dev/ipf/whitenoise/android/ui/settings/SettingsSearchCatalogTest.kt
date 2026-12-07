package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsSearchCatalogTest {
    private val root =
        generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
    private val catalog = settingsSearchCatalog()

    @Test fun everyDestinationHasAnEntryAndIdsAreUnique() {
        val ids = catalog.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        val destinations =
            JSONObject(File(root, "docs/settings-search-coverage.json").readText()).getJSONObject("destinations")
        assertEquals(SettingsDetail.entries.map { it.name }.toSet(), destinations.keys().asSequence().toSet())
        destinations.keys().forEach { name ->
            assertTrue(name, destinations.getJSONObject(name).getString("catalog_id") in ids)
        }
        catalog.forEach { entry ->
            entry.itemKey?.takeUnless { it.startsWith("search.") }?.let { key ->
                assertTrue(key, SettingsHomeSection.entries.any { it.name == key })
            }
        }
    }

    @Test fun independentStableActionLabelsResolveToTheirRealControls() {
        // Expected labels come from the production widget inventory, not from catalog iteration.
        val expected =
            listOf(
                Triple(R.string.scan_qr_code, SettingsDetail.ShareConnect, "scan_qr_code"),
                Triple(R.string.share_profile, SettingsDetail.ShareConnect, "share_profile"),
                Triple(R.string.copy_public_key, SettingsDetail.ShareConnect, "copy_public_key"),
                Triple(R.string.report_bug_open_github, SettingsDetail.BugReport, "open_github"),
                Triple(R.string.refresh, SettingsDetail.KeyPackages, "refresh"),
                Triple(R.string.republish, SettingsDetail.KeyPackages, "republish"),
                Triple(R.string.developer_publish_new, SettingsDetail.KeyPackages, "publish_new"),
            )
        expected.forEach { (label, destination, anchor) ->
            val entry = catalog.single { it.titleRes == label && it.destination == destination }
            assertEquals(anchor, entry.rowKey)
            assertFalse(entry.developerRequired)
            assertEquals(destination != SettingsDetail.BugReport, entry.accountRequired)
        }
        val support = catalog.single { it.titleRes == R.string.start_chat && it.destination == SettingsDetail.Support }
        assertEquals("search.SupportScreen.5", support.itemKey)
        assertTrue(support.accountRequired)
        assertTrue(catalog.any { it.titleRes == R.string.settings_donate && it.destination == SettingsDetail.Donate })
        assertTrue(catalog.any { it.titleRes == R.string.restore_default_relays })
        assertTrue(catalog.any { it.titleRes == R.string.folder_new_title })
    }

    /** The Devices row is still found by the words of its earlier name, which the rest of the app keeps using. */
    @Test fun devicesRowIsFoundByItsEarlierName() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val documents =
            prepareSettingsSearch(catalog, SettingsSearchEligibility(true, false, false, true)) {
                context.getString(it)
            }
        listOf("devices", "linked", "linked devices", "link device").forEach { query ->
            assertTrue(query, searchSettings(documents, query).any { it.entry.id == "Account.linked_devices" })
        }
    }

    @Test fun localizedShareMenuLabelsResolveToOneExistingShareTrigger() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val documents =
            prepareSettingsSearch(catalog, SettingsSearchEligibility(true, false, false, true)) {
                context.getString(it)
            }
        listOf(R.string.share_profile_url, R.string.share_profile_picture, R.string.share_connect_save_to_gallery)
            .forEach { label ->
                val matches =
                    searchSettings(documents, context.getString(label))
                        .filter { it.entry.destination == SettingsDetail.ShareConnect }
                assertEquals(listOf("ShareConnect.share"), matches.map { it.entry.id })
                assertEquals("share_profile", matches.single().entry.rowKey)
            }
    }

    @Test fun prerequisiteVariantsOmitHiddenControlsWithoutHidingVisibleDisabledControls() {
        fun ids(eligibility: SettingsSearchEligibility) = catalog.filter(eligibility::allows).map { it.id }.toSet()
        val public = ids(SettingsSearchEligibility(false, false, true, false))
        assertFalse("Account.private_key" in public)
        assertFalse("Developer.quarantined_groups" in public)
        assertFalse("Notifications.push" in public)
        assertFalse("Appearance.action_color" in public)
        assertTrue("Notifications.local" in public)
        assertTrue("DevicePrivacy.device_authentication" in public)
        val eligible = SettingsSearchEligibility(true, true, false, true)
        assertTrue(
            ids(
                eligible,
            ).containsAll(
                listOf(
                    "Account.private_key",
                    "Developer.quarantined_groups",
                    "Notifications.push",
                    "Appearance.action_color",
                ),
            ),
        )
        val withdrawn =
            eligible.copy(
                hiddenIds = setOf("Privacy.auto_lock", "TextToSpeech.voice", "Home.update_controls"),
            )
        assertFalse(ids(withdrawn).contains("Privacy.auto_lock"))
        assertFalse(ids(withdrawn).contains("TextToSpeech.voice"))
        assertFalse(ids(withdrawn).contains("Home.update_controls"))
    }
}
