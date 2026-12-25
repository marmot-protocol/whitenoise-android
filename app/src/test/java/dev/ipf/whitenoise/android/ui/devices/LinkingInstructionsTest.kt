package dev.ipf.whitenoise.android.ui.devices

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The linking instructions name buttons of White Noise for Linux, which is in English in every language. */
class LinkingInstructionsTest {
    /** Every language gives the computer's path as that app labels it, in both texts that explain linking. */
    @Test
    fun everyLanguageKeepsTheComputersLabels() {
        val files =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first(File::isDirectory)
                .walk()
                .filter { it.name == "linked_devices_strings.xml" }
                .toList()
        val counts = files.associate { it.parentFile.name to it.readText().split(COMPUTER_PATH).size - 1 }

        assertEquals(files.associate { it.parentFile.name to 2 }, counts)
        assertEquals("English and ten translations", 11, files.size)
    }

    private companion object {
        const val COMPUTER_PATH = "Account &amp; devices → Linked devices → Link to another device → Start linking"
    }
}
