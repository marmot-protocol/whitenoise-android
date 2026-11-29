package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The Reply or react lesson teaches reply as the default swipe, which accounts can reassign or turn off, so every
 * shipped locale names the real path to the swipe settings with the labels those screens display.
 */
class LearnActionsLessonLocalizationTest {
    @Test
    fun everyLocaleNamesTheSwipeSettingsPath() {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.exists() }
        val locales =
            res
                .listFiles { dir -> dir.isDirectory && dir.name.startsWith("values") }
                .orEmpty()
                .map(::strings)
                .filter { it.containsKey("learn_actions_body") }
        assertTrue("Expected English and translated lessons", locales.size > 1)
        locales.forEach { strings ->
            val path = listOf("settings", "chats", "gestures_title").joinToString(" → ") { strings.getValue(it) }
            val body = strings.getValue("learn_actions_body")
            assertTrue("Lesson must name $path: $body", body.contains(path))
        }
    }

    /** Every string in one resource directory; each locale ships its own Settings, Chats and Swipe actions labels. */
    private fun strings(dir: File): Map<String, String> {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        return dir
            .listFiles { file -> file.extension == "xml" }
            .orEmpty()
            .flatMap { file ->
                val nodes = builder.parse(file).getElementsByTagName("string")
                (0 until nodes.length).map { index ->
                    val node = nodes.item(index)
                    node.attributes.getNamedItem("name").nodeValue to node.textContent
                }
            }.toMap()
    }
}
