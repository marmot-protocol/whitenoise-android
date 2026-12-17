package dev.ipf.whitenoise.android.ui.common

import dev.ipf.whitenoise.android.ui.settings.peopleConditionRows
import dev.ipf.whitenoise.android.ui.settings.withSavedPeople
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerSearchTest {
    private val hex = "a".repeat(64)
    private val npub = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    private val alice = WhiteNoisePickerItem.person(hex, "Alice", searchNpub = npub)
    private val other = WhiteNoisePickerItem.person("b".repeat(64), "Alice")

    @Test fun keyMatchesOnlyItsPersonEvenWithDuplicateNamesAndAnIdenticalFolderSeed() {
        val rows = listOf(alice, other, WhiteNoisePickerItem(hex, "Family"))
        assertEquals(listOf(alice, other), entityPickerRows(rows, PickerQuery(" aLiC ")))
        assertEquals(listOf(alice), entityPickerRows(rows, PickerQuery(hex.uppercase())))
        assertEquals(listOf(alice), entityPickerRows(rows, PickerQuery(npub.take(8))))
        assertTrue(entityPickerRows(rows, PickerQuery("npub1")).isEmpty())
        assertTrue(entityPickerRows(rows, PickerQuery("aaaaaaa")).isEmpty())
        assertEquals(listOf(other), entityPickerRows(rows, PickerQuery("alice"), setOf(other.id)))
    }

    @Test fun savedPeopleStayRemovableByFullKeyWithoutACachedProfile() {
        val condition = peopleConditionRows(listOf(other), listOf(other.id, hex))
        val notification = withSavedPeople(listOf(other), setOf(other.id, hex)) { "Unavailable" }
        for (rows in listOf(condition, notification)) {
            assertEquals(listOf(other.id, hex), rows.map { it.id })
            assertEquals(hex, entityPickerRows(rows, PickerQuery(hex)).single().id)
            assertEquals(hex, entityPickerRows(rows, PickerQuery(npub)).single().id)
            assertEquals(hex, rows.last().officialAccount)
        }
    }

    @Test fun shortHexWordsMatchNamesAndNeverSearchHiddenIdentifiers() {
        val query = PickerQuery(" Cafe ")
        assertTrue(query.matchesFolded(listOf("cafe society"), emptyList()))
        assertFalse(query.matchesFolded(emptyList(), listOf("cafebabecafebabe")))
        assertFalse(query.matchesKey("cafebabecafebabe"))
        assertTrue(PickerQuery("CAFEbabe").matchesKey("cafebabecafebabe"))
        assertFalse(PickerQuery(npub).matchesKey(hex))
    }
}
