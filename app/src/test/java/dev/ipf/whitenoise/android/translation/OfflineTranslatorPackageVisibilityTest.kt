package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Robolectric does not enforce package visibility, so discovery tests cannot catch a translator the app may no
 * longer see. This pins the real package name and the main manifest's query for it.
 */
class OfflineTranslatorPackageVisibilityTest {
    /** The discovery constant names the published Offline Translator package. */
    @Test
    fun discoveryLooksUpThePublishedPackage() {
        assertEquals("dev.davidv.translator", OFFLINE_TRANSLATOR_PACKAGE)
        assertEquals("app.offlinetranslator", PERFECT_TRANSLATOR_PACKAGE)
    }

    /** On API 30 and later the app sees the translator only through a `<queries>` package entry. */
    @Test
    fun mainManifestQueriesTheTranslatorPackage() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifest = factory.newDocumentBuilder().parse(appModuleFile("src/main/AndroidManifest.xml"))
        val queriedPackages =
            manifest.getElementsByTagName("queries").let { queries ->
                (0 until queries.length).flatMap { index ->
                    val packages = (queries.item(index) as Element).getElementsByTagName("package")
                    (0 until packages.length).map { (packages.item(it) as Element).getAttributeNS(ANDROID_NS, "name") }
                }
            }
        for (provider in TranslationProvider.entries) {
            assertTrue("<queries> lacks ${provider.packageName}", provider.packageName in queriedPackages)
        }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
