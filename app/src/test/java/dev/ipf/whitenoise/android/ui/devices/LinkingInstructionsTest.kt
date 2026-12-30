package dev.ipf.whitenoise.android.ui.devices

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The linking instructions name buttons of the iPhone and Linux apps, so they must use those apps' own labels. */
class LinkingInstructionsTest {
    private val texts =
        listOf(File("src/main/res"), File("app/src/main/res"))
            .first(File::isDirectory)
            .walk()
            .filter { it.name == "linked_devices_strings.xml" }
            .associate { it.parentFile.name to it.readText() }

    /** White Noise for Linux has three translations. Every other language names its English labels. */
    @Test
    fun everyLanguageGivesTheComputersLabels() {
        val translated =
            mapOf(
                "values-de" to
                    "Konto &amp; Geräte → Verknüpfte Geräte → Mit einem anderen Gerät verknüpfen → Verknüpfung starten",
                "values-fi" to "Tili ja laitteet → Linkitetyt laitteet → Linkitä toiseen laitteeseen → Aloita linkitys",
                "values-it" to
                    "Account e dispositivi → Dispositivi collegati → Collega a un altro dispositivo → " +
                    "Avvia il collegamento",
            )
        val english = "Account &amp; devices → Linked devices → Link to another device → Start linking"
        assertInBothTexts(IPHONE_LABELS.keys.associateWith { translated[it] ?: english })
    }

    /** White Noise for iPhone is in every language, with its own name for the button. */
    @Test
    fun everyLanguageGivesTheIphonesLabel() = assertInBothTexts(IPHONE_LABELS)

    /** Checks that both texts that explain linking have their language's label. */
    private fun assertInBothTexts(labels: Map<String, String>) {
        assertEquals("every shipped language is listed", texts.keys, labels.keys)
        labels.forEach { (language, label) ->
            TEXTS.forEach { name ->
                val text =
                    texts
                        .getValue(language)
                        .substringAfter("<string name=\"$name\">")
                        .substringBefore("</string>")
                assertTrue("$language $name lacks $label", label in text)
            }
        }
    }

    private companion object {
        val TEXTS = listOf("link_device_add_steps", "sign_in_link_there")
        val IPHONE_LABELS =
            mapOf(
                "values" to "Link to Another Device",
                "values-b+zh+Hant" to "「連結到另一台裝置」",
                "values-de" to "„Mit anderem Gerät verknüpfen“",
                "values-es" to "«Vincular a otro dispositivo»",
                "values-fi" to "Yhdistä toiseen laitteeseen",
                "values-fr" to "« Associer à un autre appareil »",
                "values-it" to "«Collega a un altro dispositivo»",
                "values-pt" to "“Vincular a outro dispositivo”",
                "values-ru" to "«Привязать к другому устройству»",
                "values-tr" to "“Başka Bir Cihaza Bağla”",
                "values-zh" to "“关联到另一台设备”",
            )
    }
}
