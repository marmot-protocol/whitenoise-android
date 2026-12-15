package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Tour sentences mark their key words with `<b>` and the swipe sentence starts with the localized swipe, so every
 * shipped translation keeps the English placeholders and the same number of marked phrases.
 */
class LearnScreenStringsLocalizationTest {
    @Test
    fun everyLocaleKeepsTheTourMarkupAndPlaceholders() {
        val res = appModuleFile("src/main/res")
        val directories =
            res
                .listFiles { dir -> dir.isDirectory && dir.name.startsWith("values") }
                .orEmpty()
                .associate { it.name to strings(it) }
        val base = directories.getValue("values").filterKeys { it.startsWith("learn_screen_") }
        assertTrue("Expected the tour strings", base.size > 50)
        val locales = directories.filterValues { strings -> base.keys.any(strings::containsKey) } - "values"
        assertTrue("Expected translated tour strings", locales.isNotEmpty())
        locales.forEach { (name, strings) ->
            base.forEach { (key, english) ->
                val text = strings[key] ?: return@forEach
                assertEquals("$name $key placeholders", placeholders(english), placeholders(text))
                assertEquals("$name $key marked phrases", english.split("<b>").size, text.split("<b>").size)
                assertEquals("$name $key closed marks", english.split("</b>").size, text.split("</b>").size)
            }
        }
    }

    private fun placeholders(text: String): List<String> {
        val found = PLACEHOLDER.findAll(text).map { it.value }
        return found.sorted().toList()
    }

    /** Every string in one resource directory, with escaped markup decoded to the `<b>` that the tour parses. */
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

    private companion object {
        val PLACEHOLDER = Regex("""%\d+\$[sd]""")
    }
}
