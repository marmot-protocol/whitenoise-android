package dev.ipf.whitenoise.android.state

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each profile-sheet request owns its launch details, and no detail survives into the next presentation. */
class PendingProfileSheetTest {
    private val npub = "npub1" + "a".repeat(58)
    private val otherNpub = "npub1" + "c".repeat(58)
    private val origin = Rect(10f, 20f, 110f, 220f)
    private val contour =
        SettingsContour(origin, RoundRect(Rect(0f, 0f, 100f, 200f), 12f, 12f), origin, Color.Red, 2f)
    private val metadata = UserProfileMetadataFfi("Alice", "Alice", null, null, null, null, null)

    /** A link opened after a row-launched sheet starts a new generation without the row's geometry or flags. */
    @Test
    fun payloadPresentationDropsThePreviousRowLaunchDetails() {
        val sheet = PendingProfileSheet()
        sheet.presentProfileWithContour(npub, groupsInCommon = true, origin = origin, contour = contour)
        val rowPresentation = sheet.pendingProfilePresentationId

        assertTrue(sheet.presentProfilePayload("marmot://profile/$otherNpub"))

        assertTrue(sheet.pendingProfilePresentationId > rowPresentation)
        assertEquals(otherNpub, sheet.pendingProfileNpub)
        assertNull(sheet.pendingProfileContour)
        assertNull(sheet.pendingProfileOrigin)
        assertFalse(sheet.pendingProfileGroupsInCommon)
    }

    /** A link opened after a user-search sheet carries neither that search's metadata nor its entry point. */
    @Test
    fun payloadPresentationDropsThePreviousDiscoveryDetails() {
        val sheet = PendingProfileSheet()
        sheet.presentDiscoveredProfile(npub, metadata, origin)

        assertTrue(sheet.presentProfilePayload("marmot://profile/$otherNpub"))

        assertNull(sheet.pendingProfileMetadata)
        assertFalse(sheet.pendingProfileFromDiscovery)
        assertNull(sheet.pendingProfileOrigin)
    }

    /** User-search metadata and its entry point belong to that sheet only, never to the next row-launched one. */
    @Test
    fun discoveryMetadataAndEntryPointDoNotLeakIntoTheNextPresentation() {
        val sheet = PendingProfileSheet()
        sheet.presentDiscoveredProfile(npub, metadata, origin)
        assertEquals(metadata, sheet.pendingProfileMetadata)
        assertTrue(sheet.pendingProfileFromDiscovery)
        assertEquals(origin, sheet.pendingProfileOrigin)

        sheet.presentProfileWithContour(otherNpub, groupsInCommon = false, origin = null, contour = contour)

        assertEquals(otherNpub, sheet.pendingProfileNpub)
        assertNull(sheet.pendingProfileMetadata)
        assertFalse(sheet.pendingProfileFromDiscovery)
        assertNull(sheet.pendingProfileOrigin)
        assertEquals(contour, sheet.pendingProfileContour)
    }

    /** A payload that is not a profile link leaves the presented sheet and its generation exactly as they were. */
    @Test
    fun unparseablePayloadLeavesTheCurrentPresentationUntouched() {
        val sheet = PendingProfileSheet()
        sheet.presentDiscoveredProfile(npub, metadata, origin)
        val presentation = sheet.pendingProfilePresentationId

        assertFalse(sheet.presentProfilePayload("https://example.com/not-a-profile"))

        assertEquals(presentation, sheet.pendingProfilePresentationId)
        assertEquals(npub, sheet.pendingProfileNpub)
        assertEquals(metadata, sheet.pendingProfileMetadata)
        assertTrue(sheet.pendingProfileFromDiscovery)
        assertEquals(origin, sheet.pendingProfileOrigin)
    }

    /** An empty launch rect is no origin, so the sheet uses its default entrance, not a zero-size one. */
    @Test
    fun emptyOriginIsTreatedAsNoOrigin() {
        val sheet = PendingProfileSheet()
        sheet.presentProfileWithContour(npub, groupsInCommon = false, origin = Rect.Zero, contour = null)
        assertNull(sheet.pendingProfileOrigin)

        sheet.presentDiscoveredProfile(npub, metadata, Rect(5f, 5f, 5f, 40f))
        assertNull(sheet.pendingProfileOrigin)
    }

    /** Dismissal advances the generation and clears every detail, so a late launch cannot reopen the old sheet. */
    @Test
    fun clearAdvancesTheGenerationAndClearsEveryDetail() {
        val sheet = PendingProfileSheet()
        sheet.presentProfileWithContour(npub, groupsInCommon = true, origin = origin, contour = contour)
        val presentation = sheet.pendingProfilePresentationId

        sheet.clearPresentedProfile()

        assertTrue(sheet.pendingProfilePresentationId > presentation)
        assertNull(sheet.pendingProfileNpub)
        assertNull(sheet.pendingProfileContour)
        assertNull(sheet.pendingProfileOrigin)
        assertFalse(sheet.pendingProfileGroupsInCommon)

        sheet.presentDiscoveredProfile(npub, metadata, origin)
        sheet.clearPresentedProfile()

        assertNull(sheet.pendingProfileNpub)
        assertNull(sheet.pendingProfileMetadata)
        assertFalse(sheet.pendingProfileFromDiscovery)
    }
}
