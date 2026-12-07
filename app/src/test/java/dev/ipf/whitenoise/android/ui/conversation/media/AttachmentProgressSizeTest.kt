package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Progress sizes share the app's size format, rounding down so a transfer never reads as further along than it is. */
@RunWith(AndroidJUnit4::class)
class AttachmentProgressSizeTest {
    /** Byte counters step by 1,000 into Android's unit abbreviations, never rounding up into the next value or unit. */
    @Test
    fun readableUnitsCoverSmallFilesAndLargeTransfers() {
        mapOf(
            0uL to "0 bytes",
            999uL to "999 bytes",
            1_000uL to "1.0 kB",
            1_599uL to "1.5 kB",
            999_999uL to "999.9 kB",
            1_000_000uL to "1.0 MB",
            1_048_576uL to "1.0 MB",
            1_000_000_000uL to "1.0 GB",
            1_000_000_000_000uL to "1.0 TB",
        ).forEach { (bytes, expected) ->
            assertEquals("$bytes bytes", isolated(expected), formatAttachmentProgressSize(bytes, Locale.US))
        }
    }

    /** The decimal separator and unit follow the UI locale rather than forcing English punctuation. */
    @Test
    fun unitsKeepLocalizedNumbers() {
        assertEquals(isolated("1,5 MB"), formatAttachmentProgressSize(1_572_864uL, Locale.GERMANY))
        assertEquals(isolated("1,5\u202FMo"), formatAttachmentProgressSize(1_572_864uL, Locale.FRANCE))
    }

    /** Native unsigned sizes above Long.MAX_VALUE remain positive and do not overflow. */
    @Test
    fun fullUnsignedByteRangeIsRepresentable() {
        assertEquals(isolated("18,446.7 PB"), formatAttachmentProgressSize(ULong.MAX_VALUE, Locale.US))
    }

    /** [text] isolated as the shared formatter returns it, so it keeps its order inside right-to-left text. */
    private fun isolated(text: String): String = "\u2068$text\u2069"
}
