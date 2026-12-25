package dev.ipf.whitenoise.android.ui.medialibrary

import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test

/** Global and per-chat media lists must agree on calendar, digits and month order. */
class MediaMonthLabelCoverageTest {
    /** Every list of shared files heads its months through [monthLabel] in the UI locale. */
    @Test fun allLibrariesFormatMonthHeadingsWithTheUiLocale() {
        val headers =
            mapOf(
                "chats/GlobalAttachmentBrowser" to "key.month",
                "medialibrary/MonthSectionedColumn" to "section.monthKey",
                "medialibrary/SharedMediaTileGrid" to "section.monthKey",
            )
        for ((file, month) in headers) {
            assertTrue(file, "monthLabel($month, LocalConfiguration.current.locales[0])" in mainSource("ui/$file.kt"))
        }
    }
}
