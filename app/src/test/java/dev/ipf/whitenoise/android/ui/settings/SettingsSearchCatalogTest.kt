package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SCOPED_SETTINGS
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    private val inventory = JSONObject(File(root, "docs/settings-search-coverage.json").readText())

    /** Translation discloses the active provider on the settings page reached from search. */
    @Test fun automaticTranslationSearchOmitsTheProviderSpecificWarning() {
        val automatic = catalog.single { it.id == "ChatDefaults.translation.enabled" }
        assertEquals(SettingsDetail.ChatDefaults, automatic.destination)
        assertNull(automatic.summaryRes)
    }

    @Test fun independentDestinationAndSourceControlInventoryHasNoUnreviewedGaps() {
        val ids = catalog.map { it.id }.toSet()
        val destinations = inventory.getJSONObject("destinations")
        assertEquals(SettingsDetail.entries.map { it.name }.toSet(), destinations.keys().asSequence().toSet())
        destinations.keys().forEach { name ->
            assertTrue("$name", destinations.getJSONObject(name).getString("catalog_id") in ids)
        }
        val sources = inventory.getJSONObject("sources")
        sources.keys().forEach { path ->
            val source = File(root, path).readText()
            val declarations =
                Regex("""\b(?:row|switchRow|linkRow|actionRow)\(\s*([^,\n)]+)""")
                    .findAll(source)
                    .map { it.groupValues[1] }
                    .toSet()
            val controls = sources.getJSONObject(path).getJSONArray("controls")
            val reviewed = (0 until controls.length()).map { controls.getJSONObject(it) }
            assertEquals(path, declarations, reviewed.map { it.getString("declaration") }.toSet())
            reviewed.forEach { control ->
                if (control.has("represented_by")) {
                    assertTrue("$path $control", control.getString("represented_by") in ids)
                } else {
                    assertTrue("$path $control", control.getString("excluded").length >= 20)
                }
            }
        }
    }

    @Test fun explicitNonRowAnchorsReferToProductionWidgets() {
        val sources = inventory.getJSONObject("sources")
        sources.keys().forEach { path ->
            val controls = sources.getJSONObject(path).optJSONArray("non_row_controls")
            if (controls != null) {
                val source = File(root, path).readText()
                (0 until controls.length()).forEach { index ->
                    val control = controls.getJSONObject(index)
                    if (control.has("anchor")) assertTrue(path, source.contains(control.getString("anchor")))
                    assertTrue(path, catalog.any { it.id == control.getString("represented_by") })
                }
            }
        }
    }

/** Every search entry has a valid id and points at a row or section that really exists. */
    @Test fun stableIdsAndActualAnchorsAreValidAndBounded() {
        assertEquals(catalog.size, catalog.map { it.id }.distinct().size)
        assertTrue(catalog.size in 50..256)
        val sourceRoot = File(root, "app/src/main/java/dev/ipf/whitenoise/android/ui/settings")
        val sources =
            sourceRoot
                .listFiles()
                .orEmpty()
                .filter { it.extension == "kt" }
                .associate { it.name to it.readText() }
        val translationSource =
            File(root, "app/src/main/java/dev/ipf/whitenoise/android/translation/TranslationSettings.kt").readText()
        val all = (sources.values + translationSource).joinToString("\n")
        catalog.forEach { entry ->
            entry.itemKey?.let { key ->
                if (key.startsWith("search.")) {
                    assertTrue("${entry.id}: $key", all.contains("item(key = \"$key\")"))
                } else {
                    assertTrue(key, SettingsHomeSection.entries.any { it.name == key })
                }
            }
            entry.rowKey?.let { row ->
                val rowCall = Regex("""\b(?:row|switchRow|linkRow|actionRow)\(\s*"${Regex.escape(row)}"[,)]""")
                val literal = rowCall.containsMatchIn(all) || all.contains("SettingsSearchRowReveal(\"$row\"")
                val generated =
                    entry.id.startsWith("Data.download.") ||
                        entry.id.startsWith("Gestures.") ||
                        entry.id.startsWith("ChatHeader.") ||
                        (entry.id.startsWith("ChatDefaults.") && SCOPED_SETTINGS.any { it.key.id == row }) ||
                        SettingsHomeRow.entries.any { it.name == row }
                assertTrue("${entry.id}: invalid row $row", literal || generated)
            }
        }
    }

    /** Copy and Share are one row, so its single entry carries both labels. */
    @Test fun setupPromptEntryCarriesTheCopyAndShareLabels() {
        val prompt = catalog.single { it.id == "AiAgents.setup_prompt" }
        assertEquals(R.string.ai_agents_copy_setup_prompt, prompt.titleRes)
        assertTrue(R.string.ai_agents_share_setup_prompt in prompt.additionalAliasLabelRes)
    }

    /** Every settings destination has a catalog entry and the entry ids are unique. */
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

    /** Searching for files targets the switch in Device protection, including before sign-in. */
    @Test fun externalFileConfirmationHasADevicePrivacyTarget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val documents =
            prepareSettingsSearch(catalog, SettingsSearchEligibility(false, false, false, true)) {
                context.getString(it)
            }
        val entry =
            searchSettings(documents, "opening files")
                .single { it.entry.id == "DevicePrivacy.ask_before_opening_files" }
                .entry
        assertEquals(SettingsDetail.DevicePrivacy, entry.destination)
        assertEquals("search.DevicePrivacy.2", entry.itemKey)
        assertEquals("ask_before_opening_files", entry.rowKey)
    }

    /** Asking about quantum safety finds the device check while developer mode is off. */
    @Test fun quantumSafeSearchFindsTheDeviceCheckWithDeveloperModeOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val signedIn = SettingsSearchEligibility(true, false, false, true)
        val documents = prepareSettingsSearch(catalog, signedIn) { context.getString(it) }
        val entries = searchSettings(documents, "quantum-safe").map { it.entry }
        val entry = entries.single { it.id == "Developer.key_packages" }
        assertEquals(SettingsDetail.Developer, entry.destination)
        assertEquals("search.Developer.7", entry.itemKey)
        assertEquals("key_packages", entry.rowKey)
        assertFalse(entry.developerRequired)
    }

    /** Someone who wonders why the phone is so quiet during a dictation finds the switch by what it silences. */
    @Test fun pauseOtherAudioIsFoundByWhatItSilences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val signedOut = SettingsSearchEligibility(false, false, false, true)
        val documents = prepareSettingsSearch(catalog, signedOut) { context.getString(it) }
        val queries = listOf("pause other audio", "music", "dictation notifications", "silent", "inside white noise")
        queries.forEach { query ->
            val found = searchSettings(documents, query).map { it.entry }
            val entry = found.single { it.id == "Dictation.pause_other_audio" }
            assertEquals(query, SettingsDetail.Dictation, entry.destination)
            assertEquals(query, "pause_other_audio", entry.rowKey)
        }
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
            ids(eligible).containsAll(
                listOf(
                    "Account.private_key",
                    "Developer.quarantined_groups",
                    "Notifications.push",
                    "Appearance.action_color",
                ),
            ),
        )
        val withdrawn =
            eligible.copy(hiddenIds = setOf("Privacy.auto_lock", "TextToSpeech.voice", "Home.update_controls"))
        assertFalse(ids(withdrawn).contains("Privacy.auto_lock"))
        assertFalse(ids(withdrawn).contains("TextToSpeech.voice"))
        assertFalse(ids(withdrawn).contains("Home.update_controls"))
    }

    /** The consolidated catalog keeps its section order and its explicit anchor overrides. */
    @Test fun consolidatedCatalogPreservesSectionOrderAndAnchorOverrides() {
        val byId = catalog.associateBy { it.id }
        val expectedOrder =
            listOf(
                "home.Profile",
                "Account.linked_devices",
                "home.LearnWhiteNoise",
                "home.VoiceNotes",
                "Appearance.action_color",
                "Data.manage_storage",
                "ManageStorage.keep_media",
                "Data.reset",
                "DevicePrivacy.screen_security",
                "TextToSpeech.engine",
                "Dictation.provider",
                "DiagnosticsImprovements.delivery",
                "Developer.developer_mode",
                "AiAgents.public_key",
                "ChatFolders.restore",
                "CustomEmoji.emoji_sets",
                "CustomEmoji.choose_photo",
                "AccountKeys.copy_private_key",
            )
        val positions = expectedOrder.map { id -> catalog.indexOfFirst { it.id == id } }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)

        val linkedDevices = byId.getValue("Account.linked_devices")
        assertEquals("search.Account.1", linkedDevices.itemKey)
        assertEquals("linked_devices", linkedDevices.rowKey)
        assertEquals(R.string.settings_search_alias_linked_devices, linkedDevices.aliasesRes)
        assertTrue(linkedDevices.accountRequired)

        val learn = byId.getValue("home.LearnWhiteNoise")
        assertEquals(SettingsDetail.LearnWhiteNoise, learn.destination)
        assertEquals(R.string.settings_help_support, learn.categoryRes)
        assertFalse(learn.accountRequired)

        assertEquals("keep", byId.getValue("ManageStorage.keep_media").rowKey)
        assertEquals("search.DataUsage.10", byId.getValue("Data.manage_storage").itemKey)
        assertEquals("search.DictationSettings.4", byId.getValue("Dictation.provider").itemKey)
        val translationProvider = byId.getValue("Translation.provider")
        assertEquals(SettingsDetail.Translation, translationProvider.destination)
        assertEquals("search.TranslationSettings.1", translationProvider.itemKey)
        assertEquals("provider", translationProvider.rowKey)
        assertEquals(R.string.translation_provider_perfect, translationProvider.aliasesRes)
        val delivery = byId.getValue("DiagnosticsImprovements.delivery")
        assertEquals("search.DiagnosticsImprovements.delivery", delivery.itemKey)
        assertEquals("audit_delivery_status", delivery.rowKey)
        assertEquals("audit_retention", byId.getValue("DiagnosticsImprovements.retention").rowKey)
        assertEquals("select_audit_files", byId.getValue("DiagnosticsImprovements.choose_audit_files").rowKey)

        val emojiSets = byId.getValue("CustomEmoji.emoji_sets")
        assertEquals(SettingsDetail.EmojiSets, emojiSets.destination)
        assertEquals(null, emojiSets.itemKey)
        assertEquals(null, emojiSets.rowKey)
        assertTrue(emojiSets.accountRequired)
    }

    /**
     * Each moved AI Agents row sits inside the bounded list item its catalog key names, under the label the
     * screen shows. Key-existence checks alone pass when a row moves into another existing item; these do not.
     */
    @Test fun aiAgentsSearchRowsSitInsideTheirCatalogItems() {
        val source =
            File(root, "app/src/main/java/dev/ipf/whitenoise/android/ui/settings/AiAgentsScreen.kt").readText()
        val byId = catalog.associateBy { it.id }
        val reviewKey = byId.getValue("AiAgents.review_agent_key")
        assertEquals(R.string.ai_agent_review_key, reviewKey.titleRes)
        assertEquals("search.AiAgents.6", reviewKey.itemKey)
        assertEquals("review_agent_key", reviewKey.rowKey)
        // The review row is delegated: item 6 must call its helper, and the helper alone must declare the row.
        assertTrue(
            "helper called in item 6",
            Regex("""(?m)^\s*reviewAgentKeyRow\(""").containsMatchIn(itemBlock(source, "search.AiAgents.6")),
        )
        assertTrue(
            "review row in helper",
            rowDeclaredIn(helperBlock(source, "reviewAgentKeyRow"), "review_agent_key"),
        )
        val copyMyKey = byId.getValue("AiAgents.public_key")
        assertEquals(R.string.ai_agents_copy_my_public_key, copyMyKey.titleRes)
        assertEquals("search.AiAgents.7", copyMyKey.itemKey)
        assertEquals("public_key", copyMyKey.rowKey)
        assertTrue("public_key in item 7", rowDeclaredIn(itemBlock(source, "search.AiAgents.7"), "public_key"))
        val guide = byId.getValue("AiAgents.docs")
        assertEquals(R.string.ai_agents_setup_guide, guide.titleRes)
        assertEquals("search.AiAgents.10", guide.itemKey)
        assertEquals("docs", guide.rowKey)
        assertTrue("docs in item 10", rowDeclaredIn(itemBlock(source, "search.AiAgents.10"), "docs"))
    }

    /** The bounded source of one settings list item: from its `item(key = …)` line to the item's closing brace. */
    private fun itemBlock(
        source: String,
        key: String,
    ): String {
        val start = Regex("""item\(key = "${Regex.escape(key)}"\)""").find(source)!!.range.first
        return boundedBlock(source, start)
    }

    /** The bounded body of one top-level helper: from its `fun` line to the helper's closing brace. */
    private fun helperBlock(
        source: String,
        name: String,
    ): String {
        val start = Regex("""fun\s+(?:SettingsGroupScope\.)?${Regex.escape(name)}\s*\(""").find(source)!!.range.first
        return boundedBlock(source, start)
    }

    /** Source from [start] through the matching closing brace of the first block opened there; never to EOF. */
    private fun boundedBlock(
        source: String,
        start: Int,
    ): String {
        var depth = 0
        var opened = false
        for (index in start until source.length) {
            when (source[index]) {
                '{' -> {
                    depth++
                    opened = true
                }
                '}' -> {
                    depth--
                    if (opened && depth == 0) return source.substring(start, index + 1)
                }
            }
        }
        return ""
    }

    /** Whether [block] declares the settings row [rowKey] directly. */
    private fun rowDeclaredIn(
        block: String,
        rowKey: String,
    ): Boolean {
        val rowCall = Regex("""\b(?:row|switchRow|linkRow|actionRow)\(\s*"${Regex.escape(rowKey)}"[,)]""")
        return rowCall.containsMatchIn(block)
    }
}
