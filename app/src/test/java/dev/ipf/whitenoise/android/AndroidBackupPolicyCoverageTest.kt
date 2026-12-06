package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Keeps every app data domain out of platform backup and device transfer. */
class AndroidBackupPolicyCoverageTest {
    private val appSource =
        listOf(File("src/main"), File("app/src/main")).first { File(it, "AndroidManifest.xml").isFile }
    private val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()

    /** Resolves the manifest's actual rule files and checks every backup mode independently. */
    @Test
    fun applicationOptsOutAndEveryRuleSectionExcludesAllDomains() {
        val manifest = parser.parse(File(appSource, "AndroidManifest.xml")).documentElement
        val application = manifest.elements().single { it.tagName == "application" }
        assertEquals("false", application.getAttributeNS(ANDROID_NAMESPACE, "allowBackup"))

        val legacy = platformRules(application, "fullBackupContent")
        assertEquals("full-backup-content", legacy.tagName)
        assertDomainExclusions(legacy)

        val modern = platformRules(application, "dataExtractionRules")
        assertEquals("data-extraction-rules", modern.tagName)
        val sections = modern.elements()
        assertEquals(listOf("cloud-backup", "device-transfer"), sections.map(Element::getTagName).sorted())
        sections.forEach(::assertDomainExclusions)
    }

    /** Reads the resource selected by the specified namespaced manifest attribute. */
    private fun platformRules(
        application: Element,
        attribute: String,
    ): Element {
        val reference = application.getAttributeNS(ANDROID_NAMESPACE, attribute)
        require(reference.startsWith("@xml/")) { "$attribute must select an XML resource" }
        return parser.parse(File(appSource, "res/xml/${reference.removePrefix("@xml/")}.xml")).documentElement
    }

    /** Requires one root-level exclusion per documented domain, including device-protected storage. */
    private fun assertDomainExclusions(section: Element) {
        val rules = section.elements()
        rules.forEach { rule ->
            assertEquals(section.tagName, "exclude", rule.tagName)
            assertEquals(section.tagName, ".", rule.getAttribute("path"))
        }
        val names = rules.map { it.getAttribute("domain") }.sorted()
        assertEquals(section.tagName, backupDomains.sorted(), names)
    }

    /** Returns immediate child elements so an exclusion under a different mode cannot satisfy this mode. */
    private fun Element.elements(): List<Element> {
        val nodes = childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        val backupDomains =
            setOf(
                "root",
                "file",
                "database",
                "sharedpref",
                "external",
                "device_root",
                "device_file",
                "device_database",
                "device_sharedpref",
            )
    }
}
