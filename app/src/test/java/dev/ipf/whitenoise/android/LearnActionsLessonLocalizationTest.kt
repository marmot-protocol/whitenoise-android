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
        val directories =
            res
                .listFiles { dir -> dir.isDirectory && dir.name.startsWith("values") }
                .orEmpty()
                .associate { it.name to strings(it) }
        val base = directories.getValue("values")
        val keys = listOf("settings", "chats", "gestures_title", "learn_actions_body")
        // A locale that translates any of these shows its own labels, falling back to English for the rest.
        val locales = directories.filterValues { strings -> keys.any(strings::containsKey) }
        assertTrue("Expected English and translated lessons", locales.size > 1)
        locales.forEach { (name, strings) ->
            val text = { key: String -> strings[key] ?: base.getValue(key) }
            val path = keys.dropLast(1).joinToString(" → ", transform = text)
            val body = text("learn_actions_body")
            assertTrue("$name lesson must name $path: $body", body.contains(path))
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
