package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The one-shot conversion of an untouched pre-#2699 matrix to the metered-safe default. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MediaAutoDownloadMigrationTest {
    private lateinit var preferences: SharedPreferences

    /** Each case starts from an empty preference store. */
    @Before
    fun setUp() {
        preferences =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSharedPreferences("media-auto-download-migration-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
    }

    /** An untouched old default becomes the metered-safe default and is rewritten to disk. */
    @Test
    fun untouchedOldDefaultBecomesTheSafeDefault() {
        val migrated = migrate(MediaAutoDownloadMatrix.LEGACY_METERED_IMAGE_DEFAULT)

        assertEquals(MediaAutoDownloadMatrix.DEFAULT, migrated)
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, stored())
    }

    /** A v1 user who disabled metered photos looks like the v2 default but made an explicit choice. */
    @Test
    fun earlierMeteredOptOutSurvivesASkippedUpgrade() {
        val updated = migrate(MediaAutoDownloadMatrix.DEFAULT)
        val paid = setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered)
        assertEquals(false, updated.shouldAutoDownload(MediaAutoDownloadType.Image, paid))
        assertEquals(false, preferences.consumeMobileDownloadNotice(KEY))
    }

    /** V2 defaults stage one notice even if a background load precedes the UI. */
    @Test
    fun defaultNoticeIsConsumedOnlyOnce() {
        preferences.edit().putInt("$KEY:version", 2).apply()
        migrate(MediaAutoDownloadMatrix.DEFAULT)
        migrate(stored())
        assertEquals(false, preferences.consumeMobileDownloadNotice(OTHER_KEY))
        assertEquals(true, preferences.consumeMobileDownloadNotice(KEY))
        migrate(stored())
        assertEquals(false, preferences.consumeMobileDownloadNotice(KEY))
    }

    /** Exhaustively preserve the prior effective cellular, roaming and Wi-Fi costs for customized accounts. */
    @Test
    fun customMatrixPreservesEachRouteUntilEdited() {
        val type = MediaAutoDownloadType.Video
        val mobile = MediaAutoDownloadNetwork.Mobile
        val metered = MediaAutoDownloadNetwork.Metered
        val networks = MediaAutoDownloadNetwork.entries
        repeat(1 shl networks.size) { mask ->
            preferences.edit().remove("$KEY:version").apply()
            val rows = networks.filter { mask and (1 shl it.ordinal) != 0 }
            val custom = MediaAutoDownloadMatrix(rows.map { type to it }.toSet())
            val updated = migrate(custom)
            assertEquals(updated, stored())
            assertEquals(metered in rows, stored().shouldAutoDownload(type, setOf(metered)))
            assertEquals(metered in rows, updated.isEnabled(type, metered))
            assertEquals(metered in rows && MediaAutoDownloadNetwork.WiFi !in rows, updated.excludesHotspots(type))
            assertEquals(false, updated.withToggle(type, metered, false).shouldAutoDownload(type, setOf(metered)))
            assertEquals(false, preferences.consumeMobileDownloadNotice(KEY))
            for (wifi in listOf(true, false)) {
                for (roaming in listOf(true, false)) {
                    for (cost in listOf(true, false)) {
                        val flags = MediaAutoDownloadNetwork.matching(wifi, !wifi, roaming, cost)
                        assertEquals(flags.all { custom.isEnabled(type, it) }, updated.shouldAutoDownload(type, flags))
                    }
                }
            }
            val edited = updated.withToggle(type, mobile, false).withToggle(type, mobile, true)
            assertEquals(true, edited.shouldAutoDownload(type, setOf(mobile, metered)))
        }
    }

    /** The legacy `always` selection enables every cell and stays a deliberate opt-in. */
    @Test
    fun legacyAlwaysSelectionIsPreserved() {
        var always = MediaAutoDownloadMatrix(emptySet())
        MediaAutoDownloadType.entries.forEach { type ->
            MediaAutoDownloadNetwork.entries.forEach { network ->
                always = always.withToggle(type, network, on = true)
            }
        }

        assertEquals(always, migrate(always))
    }

    /** Once stamped, the migration never runs again, so a later metered opt-in survives a reload. */
    @Test
    fun explicitMeteredOptInSurvivesAReload() {
        migrate(MediaAutoDownloadMatrix.LEGACY_METERED_IMAGE_DEFAULT)
        val optIn =
            MediaAutoDownloadMatrix.DEFAULT
                .withToggle(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, on = true)
        persistMediaAutoDownloadMatrix(preferences, KEY, optIn)

        assertEquals(optIn, migrate(optIn))
        assertEquals(optIn, stored())
    }

    /** An account seeded after the change is already current and is left alone. */
    @Test
    fun seededAccountIsNotMigratedAgain() {
        persistMediaAutoDownloadMatrix(preferences, KEY, MediaAutoDownloadMatrix.DEFAULT)
        val optIn =
            MediaAutoDownloadMatrix.DEFAULT
                .withToggle(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.Metered, on = true)
        persistMediaAutoDownloadMatrix(preferences, KEY, optIn)

        assertEquals(optIn, migrate(optIn))
    }

    /** Each account carries its own version stamp, so one migration cannot speak for another. */
    @Test
    fun migrationIsScopedToOneAccountKey() {
        migrate(MediaAutoDownloadMatrix.LEGACY_METERED_IMAGE_DEFAULT)

        val otherAccount =
            migratedMediaAutoDownloadMatrix(
                preferences,
                OTHER_KEY,
                MediaAutoDownloadMatrix.LEGACY_METERED_IMAGE_DEFAULT,
            )
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, otherAccount)
    }

    /** Runs the migration for this account's key. */
    private fun migrate(stored: MediaAutoDownloadMatrix) = migratedMediaAutoDownloadMatrix(preferences, KEY, stored)

    /** The matrix currently on disk for this account. */
    private fun stored() = MediaAutoDownloadMatrix.fromPreference(preferences.getString(KEY, null))

    private companion object {
        const val KEY = "media_auto_download_matrix:account-a"
        const val OTHER_KEY = "media_auto_download_matrix:account-b"
    }
}
