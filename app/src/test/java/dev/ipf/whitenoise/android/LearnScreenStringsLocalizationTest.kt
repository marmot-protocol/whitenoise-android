package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Tour sentences mark their key words with `<b>` and the swipe sentence starts with the localized swipe, so every
 * shipped translation keeps the English placeholders and the same number of marked phrases. Every sentence keeps
 * plain words beside its bold ones, and the English copy names a long press one way only.
 */
class LearnScreenStringsLocalizationTest {
    private val directories by lazy {
        appModuleFile("src/main/res")
            .listFiles { dir -> dir.isDirectory && dir.name.startsWith("values") }
            .orEmpty()
            .associate { it.name to strings(it) }
    }

    @Test
    fun everySentenceHasBoldAndPlainWordsInEveryLocale() {
        directories.forEach { (name, strings) ->
            strings
                .filterKeys { it.startsWith("learn_screen_") && !it.endsWith("_title") && it !in NOT_SENTENCES }
                .forEach { (key, text) ->
                    assertTrue("$name $key marks a key phrase", "<b>" in text)
                    val plain = text.replace(MARKED, "").replace(PLACEHOLDER, "")
                    assertTrue("$name $key keeps plain words beside the bold ones", plain.any(Char::isLetter))
                }
        }
    }

    @Test
    fun englishTourSaysTouchAndHoldForEveryLongPress() {
        directories
            .getValue("values")
            .filterKeys { it.startsWith("learn_") }
            .forEach { (key, text) ->
                val plain = text.replace(Regex("</?b>"), "").lowercase()
                assertFalse("$key: \"$text\"", LONG_PRESS.containsMatchIn(plain))
                Regex("""\bhold\b""").findAll(plain).forEach { hold ->
                    assertTrue("$key: \"$text\"", plain.substring(0, hold.range.first).endsWith("touch and "))
                }
            }
    }

    @Test
    fun everyLocaleKeepsTheTourMarkupAndPlaceholders() {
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
        val MARKED = Regex("""<b>.*?</b>""", RegexOption.DOT_MATCHES_ALL)
        val NOT_SENTENCES = setOf("learn_screen_position")
        val LONG_PRESS = Regex("""long[ -]?press|press and hold|tap and hold""")
    }
}
