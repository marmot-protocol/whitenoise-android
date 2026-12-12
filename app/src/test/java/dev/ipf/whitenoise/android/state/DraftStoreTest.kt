package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference

class DraftStoreTest {
    private fun store(clock: (() -> Long)? = null) =
        if (clock != null) DraftStore(InMemoryDraftPersistence(), clock) else DraftStore(InMemoryDraftPersistence())

    private fun storeWith(
        vararg groups: Pair<String, String>,
        clock: (() -> Long)? = null,
    ) = store(clock).apply { groups.forEach { (group, text) -> put(text, group) } }

    private fun persistence(vararg entries: Pair<String, String>): InMemoryDraftPersistence {
        val backing = InMemoryDraftPersistence()
        entries.forEach { (k, v) -> backing.write(k, v) }
        return backing
    }

    private fun DraftStore.put(
        text: String,
        group: String = "g",
        account: String = "a",
    ) = set(account, group, TextFieldValue(text))

    private fun DraftStore.trackSortNotifications(): () -> Int {
        var count = 0
        onDraftSortOrderChanged = { count++ }
        return { count }
    }

    private fun DraftStore.assertEmpty(
        group: String = "g",
        account: String = "a",
    ) {
        assertNull(get(account, group))
        assertNull(draftedAtSecondsFor(account, group))
    }

    private fun DraftStore.assertDraftedAt(
        seconds: Long,
        group: String = "g",
    ) {
        assertEquals(seconds.toULong(), draftedAtSecondsFor("a", group))
        assertEquals(seconds, getDraft("a", group)?.draftedAtSeconds)
    }

    private fun runMigration(
        legacy: Map<String, String>,
        existingSecureKeys: Set<String> = emptySet(),
        persistOk: Boolean = true,
    ): Triple<Map<String, String>, Boolean, Boolean> {
        val persisted = mutableMapOf<String, String>()
        var persistCalled = false
        var legacyWiped = false
        migrateDrafts(
            legacy,
            existingSecureKeys,
            persistSecure = {
                persistCalled = true
                if (persistOk) persisted.putAll(it)
                persistOk
            },
            clearLegacy = { legacyWiped = true },
        )
        return Triple(persisted, persistCalled, legacyWiped)
    }

    private fun captureReads(block: () -> Unit): Set<Any> {
        val reads = HashSet<Any>()
        val snapshot = Snapshot.takeSnapshot { reads.add(it) }
        return try {
            snapshot.enter(block)
            reads
        } finally {
            snapshot.dispose()
        }
    }

    private fun captureChanges(block: () -> Unit): Set<Any> {
        val changed = HashSet<Any>()
        val handle = Snapshot.registerApplyObserver { c, _ -> changed.addAll(c) }
        return try {
            Snapshot.withMutableSnapshot(block)
            changed
        } finally {
            handle.dispose()
        }
    }

    @Test
    fun editingOneDraftDoesNotInvalidateReadersOfAnotherDraft() {
        val s = storeWith("g1" to "one", "g2" to "two")
        val g1Reads = captureReads { s.get("a", "g1") }
        val g2Changed = captureChanges { s.put("two-edited", "g2") }
        assertTrue("editing g2 must not touch the state g1's reader depends on", g1Reads.intersect(g2Changed).isEmpty())
    }

    @Test
    fun getReturnsNullWhenNoDraft() {
        assertNull(store().get(accountRef = "a", groupIdHex = "g"))
    }

    @Test
    fun repeatedReadMissesDoNotGrowInMemoryStateWithoutBound() {
        val s = store()
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 25) { i -> assertNull(s.get("a", "missing-$i")) }
        assertEquals(DraftStore.MAX_IN_MEMORY_DRAFT_STATES, s.draftStateCountForTest())
    }

    @Test
    fun repeatedAuthoritativeHydrationDoesNotGrowInMemoryStateWithoutBound() {
        val s = store()
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 25) { i ->
            s.hydrate("a", "g-$i", "draft", draftedAtMs = i.toLong())
        }
        assertEquals(DraftStore.MAX_IN_MEMORY_DRAFT_STATES, s.draftStateCountForTest())
    }

    @Test
    fun clearingEvictedNonEmptyDraftRemovesItsCachedValue() {
        val s = storeWith("evicted" to "draft")
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES) { i ->
            s.hydrate("a", "g-$i", "draft-$i", draftedAtMs = i.toLong())
        }
        s.put("", "evicted")
        assertNull(s.get("a", "evicted"))
    }

    @Test
    fun hydrationNotifiesWhenAuthoritativeSortTimestampChanges() {
        val s = store()
        val notifications = s.trackSortNotifications()
        s.hydrate("a", "g", "draft", draftedAtMs = 1_000)
        s.hydrate("a", "g", "draft", draftedAtMs = 1_000, replaceExisting = true)
        s.hydrate("a", "g", "draft", draftedAtMs = 2_000, replaceExisting = true)
        assertEquals(2, notifications())
    }

    @Test
    fun authoritativeTimestampUpdatesTheCapturedDraftSnapshot() {
        val s = storeWith("g" to "draft") { 100L }
        s.applyAuthoritativeTimestamp("a", "g", draftedAtMs = 250_000)
        s.assertDraftedAt(250L)
    }

    @Test
    fun repeatedAuthoritativeTimestampDoesNotResignalOrRegress() {
        val s = storeWith("g" to "draft") { 100L }
        val notifications = s.trackSortNotifications()
        listOf(250_000L, 250_999L, 200_000L).forEach { s.applyAuthoritativeTimestamp("a", "g", draftedAtMs = it) }
        assertEquals(250uL, s.draftedAtSecondsFor("a", "g"))
        assertEquals(1, notifications())
    }

    @Test
    fun replacingIdenticalSummariesDoesNotResignalAndKeepsAccountsIsolated() {
        val s = store()
        val notifications = s.trackSortNotifications()
        s.replaceSummaries("a", mapOf("g" to 500_000L))
        s.replaceSummaries("a", mapOf("g" to 500_999L))
        s.replaceSummaries("b", mapOf("g" to 900_000L))
        assertEquals(500uL, s.draftedAtSecondsFor("a", "g"))
        assertEquals(900uL, s.draftedAtSecondsFor("b", "g"))
        assertEquals(2, notifications())
    }

    @Test
    fun delayedSummaryCannotRegressANewerAcceptedSaveTimestamp() {
        val s = storeWith("g" to "draft") { 100L }
        val request = s.captureSummaryRefresh("a")
        s.applyAuthoritativeTimestamp("a", "g", draftedAtMs = 250_000)
        s.replaceSummaries("a", mapOf("g" to 125_000L), expected = request)
        s.assertDraftedAt(250L)
    }

    @Test
    fun delayedSummaryPreservesANewDraftButStillUpdatesUnchangedGroups() {
        val s = store()
        s.replaceSummaries("a", mapOf("unchanged" to 100_000L, "removed" to 200_000L))
        val request = s.captureSummaryRefresh("a")
        s.put("typed after request", "new")
        s.replaceSummaries("a", mapOf("unchanged" to 300_000L), expected = request)
        assertEquals("typed after request", s.get("a", "new"))
        assertTrue(s.draftedAtSecondsFor("a", "new") != null)
        assertEquals(300uL, s.draftedAtSecondsFor("a", "unchanged"))
        assertNull(s.draftedAtSecondsFor("a", "removed"))
    }

    @Test
    fun summaryRefreshSeedsSortMetadataWithoutHydratingDraftPlaintext() {
        val s = store()
        s.replaceSummaries("a", mapOf("g" to 500_000L), expected = s.captureSummaryRefresh("a"))
        assertNull(s.get("a", "g"))
        assertEquals(500uL, s.draftedAtSecondsFor("a", "g"))
    }

    @Test
    fun lateSaveTimestampStaysHiddenAndWinsIfThePendingSendFails() {
        val s = storeWith("g" to "try again") { 100L }
        val recovery = requireNotNull(s.getDraft("a", "g"))
        s.hideForPendingSend("a", "g")
        s.applyAuthoritativeTimestamp("a", "g", draftedAtMs = 250_000)
        s.assertEmpty()
        s.restoreSnapshot("a", "g", recovery)
        assertEquals("try again", s.get("a", "g"))
        s.assertDraftedAt(250L)
    }

    @Test
    fun summaryRefreshDoesNotResurfaceADraftHiddenForPendingSend() {
        val s = storeWith("g" to "sending") { 100L }
        s.hideForPendingSend("a", "g")
        s.replaceSummaries("a", mapOf("g" to 250_000L), expected = s.captureSummaryRefresh("a"))
        s.assertEmpty()
    }

    @Test
    fun settingEvictedObservedEmptyDraftUpdatesOriginalState() {
        val s = store()
        val observedReads = captureReads { assertNull(s.get("a", "observed")) }
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 1) { i -> s.get("a", "missing-$i") }
        val setChanges = captureChanges { s.put("typed", "observed") }
        assertTrue(
            "setting an evicted draft must update the state its reader still observes",
            observedReads.intersect(setChanges).isNotEmpty(),
        )
        assertEquals("typed", s.get("a", "observed"))
    }

    @Test
    fun collectedEvictedStateMetadataIsDrainedOnNextRead() {
        val s = store()
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 1) { i -> s.get("a", "missing-$i") }
        val evicted = s.evictedDraftStateReferencesForTest()
        assertTrue(evicted.isNotEmpty())
        evicted.forEach {
            it.clear()
            it.enqueue()
        }
        s.get("a", "missing-${DraftStore.MAX_IN_MEMORY_DRAFT_STATES}")
        assertEquals(0, s.evictedDraftStateReferencesForTest().size)
    }

    @Test
    fun repeatedBlankWritesForAbsentDraftsDoNotCreateEmptyStates() {
        val s = store()
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 25) { i -> s.put(" ", "missing-$i") }
        assertEquals(0, s.draftStateCountForTest())
    }

    @Test
    fun pruningReadMissesKeepsNonEmptyDraftStates() {
        val s = storeWith("kept" to "draft")
        repeat(DraftStore.MAX_IN_MEMORY_DRAFT_STATES + 25) { i -> s.get("a", "missing-$i") }
        assertEquals("draft", s.get("a", "kept"))
    }

    @Test
    fun setThenGetRoundTrips() {
        assertEquals("hello", storeWith("g" to "hello").get("a", "g"))
    }

    @Test
    fun setPersistsExactCaretPosition() {
        val s = store()
        s.set("a", "g", TextFieldValue("hello world", TextRange(6, 11)))
        val restored = s.getDraft("a", "g")!!
        assertEquals(TextFieldValue("hello world", TextRange(6, 11)), restored.textFieldValue)
        assertTrue(restored.focusOnRestore)
    }

    @Test
    fun mergeText_appendsWithoutOverwritingExistingDraft() {
        val s = storeWith("g" to "existing")
        s.mergeText("a", "g", "incoming")
        assertEquals("existing\nincoming", s.get("a", "g"))
    }

    @Test
    fun selectionOnlyChangePersistsToBackingStore() {
        val backing = InMemoryDraftPersistence()
        val s = DraftStore(backing)
        val key = draftKey("a", "g")
        s.set("a", "g", TextFieldValue("hello", TextRange(1)))
        val firstEncoded = backing.snapshot()[key]
        s.set("a", "g", TextFieldValue("hello", TextRange(4)))
        val secondEncoded = backing.snapshot()[key]
        assertTrue(firstEncoded != null && secondEncoded != null && firstEncoded != secondEncoded)
        assertEquals(TextFieldValue("hello", TextRange(4)), s.getDraft("a", "g")!!.textFieldValue)
    }

    @Test
    fun hydratesLegacyRawStringDraftWithEndSelectionAndNoFocus() {
        val restored = DraftStore(persistence(draftKey("a", "g") to "legacy draft")).getDraft("a", "g")!!
        assertEquals(TextFieldValue("legacy draft", TextRange("legacy draft".length)), restored.textFieldValue)
        assertFalse(restored.focusOnRestore)
    }

    @Test
    fun hydratesMalformedVersionedDraftSafely() {
        val malformed = "${COMPOSER_DRAFT_VERSION_PREFIX}bad"
        val restored = DraftStore(persistence(draftKey("a", "g") to malformed)).getDraft("a", "g")!!
        assertEquals(malformed, restored.textFieldValue.text)
        assertFalse(restored.focusOnRestore)
    }

    @Test
    fun legacyMigrationDropsMalformedVersionedBlobButKeepsRawText() {
        assertNull(decodeLegacyDraftForMigration("${COMPOSER_DRAFT_VERSION_PREFIX}bad"))
        assertEquals("legacy draft", decodeLegacyDraftForMigration("legacy draft"))
    }

    @Test
    fun authoritativeReconcileClearsStaleLifecycleText() {
        val s = storeWith("g" to "stale")
        s.replaceFromAuthoritative("a", "g", content = null, draftedAtMs = null)
        s.assertEmpty()
    }

    @Test
    fun setEmptyClearsDraft() {
        val s = storeWith("g" to "hello")
        s.put("")
        assertNull(s.get("a", "g"))
    }

    @Test
    fun setBlankClearsDraft() {
        val s = storeWith("g" to "hello")
        s.put("   \n\t  ")
        assertNull(s.get("a", "g"))
    }

    @Test
    fun draftsAreIsolatedPerAccount() {
        val s = store().apply { put("from A", account = "acctA") }.apply { put("from B", account = "acctB") }
        assertEquals("from A", s.get("acctA", "g"))
        assertEquals("from B", s.get("acctB", "g"))
    }

    @Test
    fun draftsAreIsolatedPerGroup() {
        val s = storeWith("g1" to "in g1", "g2" to "in g2")
        assertEquals("in g1", s.get("a", "g1"))
        assertEquals("in g2", s.get("a", "g2"))
    }

    @Test
    fun clearForAccountWipesOnlyThatAccount() {
        val s = storeWith("g" to "keep B not A").apply { put("keep B not A", account = "b") }
        s.clearAllForAccount("a")
        assertNull(s.get("a", "g"))
        assertEquals("keep B not A", s.get("b", "g"))
    }

    @Test
    fun clearForAccountToleratesDraftsCreatedDuringClear() {
        lateinit var s: DraftStore
        var createdDuringClear = false
        val backing =
            InMemoryDraftPersistence(
                onWrite = { _, value ->
                    if (value == null && !createdDuringClear) {
                        createdDuringClear = true
                        s.put("late draft", "late")
                    }
                },
            )
        s = DraftStore(backing).apply { put("existing") }
        s.clearAllForAccount("a")
        assertNull(s.get("a", "g"))
        assertEquals("late draft", s.get("a", "late"))
    }

    @Test
    fun clearForAccountDoesNotClobberDraftReplacedAfterSnapshot() {
        val s = store()
        val replacingState = ReplacingOnFirstReadState("old draft", "new draft")
        s.replaceDraftStateForTest(draftKey("a", "g"), replacingState)
        s.clearAllForAccount("a")
        assertEquals("new draft", replacingState.rawValue)
    }

    @Test
    fun persistenceLayerWritesWhenStored() {
        val backing = InMemoryDraftPersistence()
        DraftStore(backing).put("persisted")
        val stored = backing.snapshot()[draftKey("a", "g")]!!
        assertEquals("persisted", decodeComposerDraftStored(stored).textFieldValue.text)
    }

    @Test
    fun persistenceLayerDeletesWhenCleared() {
        val backing = persistence(draftKey("a", "g") to "existing")
        DraftStore(backing).put("")
        assertTrue(backing.snapshot().isEmpty())
    }

    @Test
    fun hydratesFromPersistenceOnInit() {
        assertEquals("preloaded", DraftStore(persistence(draftKey("a", "g") to "preloaded")).get("a", "g"))
    }

    @Test
    fun migrationCopiesEveryDraftThenWipesLegacyPlaintext() {
        val input = mapOf(draftKey("a", "g1") to "one", draftKey("a", "g2") to "two")
        val (secure, _, legacyWiped) = runMigration(input)
        assertEquals(input, secure)
        assertTrue("legacy plaintext must be wiped after migration", legacyWiped)
    }

    @Test
    fun migrationKeepsLegacyPlaintextWhenDurableWriteFails() {
        val (_, _, legacyWiped) = runMigration(mapOf(draftKey("a", "g1") to "one"), persistOk = false)
        assertFalse("legacy plaintext must survive a failed durable write", legacyWiped)
    }

    @Test
    fun migrationDoesNotOverwriteDraftsAlreadyInEncryptedStore() {
        val input = mapOf(draftKey("a", "g1") to "stale", draftKey("a", "g2") to "fresh")
        val (persisted, _, legacyWiped) = runMigration(input, setOf(draftKey("a", "g1")))
        assertEquals(mapOf(draftKey("a", "g2") to "fresh"), persisted)
        assertTrue("superseded plaintext should still be wiped", legacyWiped)
    }

    @Test
    fun migrationWipesPlaintextWithoutWritingWhenAllKeysAlreadyEncrypted() {
        val input = mapOf(draftKey("a", "g1") to "stale")
        val (_, persistCalled, legacyWiped) = runMigration(input, setOf(draftKey("a", "g1")))
        assertFalse("no encrypted write when all keys are superseded", persistCalled)
        assertTrue("redundant plaintext should be wiped", legacyWiped)
    }

    @Test
    fun draftedAtStampsTheStartOfDraftingAndClearsWithTheDraft() {
        var clock = 100L
        val s = store { clock }
        val signals = s.trackSortNotifications()
        assertNull(s.draftedAtSecondsFor("a", "g"))
        s.put("hi")
        assertEquals(100uL, s.draftedAtSecondsFor("a", "g"))
        assertEquals(1, signals())
        clock = 200L
        s.put("hi there")
        assertEquals(100uL, s.draftedAtSecondsFor("a", "g"))
        assertEquals(1, signals())
        s.put("")
        assertNull(s.draftedAtSecondsFor("a", "g"))
        assertEquals(2, signals())
    }

    @Test
    fun clearingADraftThatWasNeverSetDoesNotSignal() {
        val s = store()
        val signals = s.trackSortNotifications()
        s.put("")
        assertEquals(0, signals())
        assertNull(s.draftedAtSecondsFor("a", "g"))
    }

    @Test
    fun retypingAfterAClearRestampsWithTheCurrentTime() {
        var clock = 10L
        val s = storeWith("g" to "first") { clock }
        s.put("")
        clock = 999L
        s.put("again")
        assertEquals(999uL, s.draftedAtSecondsFor("a", "g"))
    }

    @Test
    fun clearAllForAccountDropsDraftedAtAndSignalsOnce() {
        val s = storeWith("g1" to "x", "g2" to "y") { 50L }
        val signals = s.trackSortNotifications()
        s.clearAllForAccount("a")
        assertNull(s.draftedAtSecondsFor("a", "g1"))
        assertNull(s.draftedAtSecondsFor("a", "g2"))
        assertEquals(1, signals())
    }

    @Test
    fun draftedAtSurvivesAProcessRestartThroughPersistence() {
        val backing = InMemoryDraftPersistence()
        DraftStore(backing) { 500L }.put("hi")
        assertEquals(500uL, DraftStore(backing).draftedAtSecondsFor("a", "g"))
    }

    @Test
    fun editingALegacyRestoredDraftStampsItSoItCanPromote() {
        val restored = DraftStore(persistence("a g" to "old draft text")) { 700L }
        assertNull(restored.draftedAtSecondsFor("a", "g"))
        restored.put("old draft text!")
        assertEquals(700uL, restored.draftedAtSecondsFor("a", "g"))
    }

    private fun draftKey(
        account: String,
        group: String,
    ) = "$account $group"

    @Suppress("UNCHECKED_CAST")
    private fun DraftStore.draftsMap(): MutableMap<String, MutableState<String?>> {
        val field = DraftStore::class.java.getDeclaredField("drafts").apply { isAccessible = true }
        return field.get(this) as MutableMap<String, MutableState<String?>>
    }

    private fun DraftStore.replaceDraftStateForTest(
        key: String,
        state: MutableState<String?>,
    ) {
        draftsMap()[key] = state
    }

    private fun DraftStore.draftStateCountForTest(): Int = draftsMap().size

    private fun DraftStore.evictedDraftStateReferencesForTest(): List<WeakReference<*>> {
        val field = DraftStore::class.java.getDeclaredField("evictedDraftStates").apply { isAccessible = true }
        return (field.get(this) as Map<*, *>).values.map { it as WeakReference<*> }
    }

    private class ReplacingOnFirstReadState(
        initial: String?,
        private val replacement: String?,
    ) : MutableState<String?> {
        private var current = initial
        private var replaced = false
        val rawValue: String? get() = current

        override var value: String?
            get() {
                val observed = current
                if (!replaced) {
                    replaced = true
                    current = replacement
                }
                return observed
            }
            set(value) {
                current = value
            }

        override fun component1(): String? = value

        override fun component2(): (String?) -> Unit = { value = it }
    }
}
