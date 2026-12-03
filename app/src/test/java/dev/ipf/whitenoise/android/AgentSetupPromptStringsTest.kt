package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The AI agent setup prompt exists in every shipped locale and keeps its guide link, rules and npub slot. */
class AgentSetupPromptStringsTest {
    private val resDir = listOf(File("src/main/res"), File("app/src/main/res")).first { it.exists() }

    private fun localeDirs(): List<File> =
        resDir
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values") }
            .filter { File(it, "strings.xml").exists() && it.name != "values-night" && it.name != "values-v31" }
            .sortedBy { it.name }

    private fun prompt(dir: File): String? {
        val file = File(dir, "agent_setup_strings.xml")
        if (!file.exists()) return null
        val nodes =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
                .documentElement
                .getElementsByTagName("string")
        return (0 until nodes.length)
            .map { nodes.item(it) }
            .firstOrNull { it.attributes.getNamedItem("name")?.nodeValue == PROMPT_KEY }
            ?.textContent
    }

    /** Every locale that ships strings also ships the setup prompt. */
    @Test
    fun everyShippedLocaleHasThePrompt() {
        val dirs = localeDirs()
        assertTrue("No shipped locales found under ${resDir.path}", dirs.size > 1)
        val missing = dirs.filter { prompt(it) == null }.map { it.name }
        assertTrue("Missing $PROMPT_KEY: $missing", missing.isEmpty())
    }

    /** Each prompt links the raw guide once, has one npub slot and keeps the untranslated anchors. */
    @Test
    fun everyPromptKeepsTheGuideRulesAndPlaceholder() {
        localeDirs().forEach { dir ->
            val prompt = prompt(dir) ?: return@forEach
            val name = dir.name
            assertEquals("$name: raw guide URL", 1, prompt.occurrences(WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW))
            assertEquals("$name: npub slot", 1, prompt.occurrences(NPUB_SLOT))
            assertEquals("$name: format arguments", 1, Regex("""%\d+\$[a-z]|%[a-z]""").findAll(prompt).count())
            listOf("sudo", "marmot-protocol/marmot-agents").forEach {
                assertTrue("$name: missing $it", prompt.contains(it))
            }
            assertFalse("$name: legacy setup", prompt.contains("github.com/marmot-protocol/mdk"))
            assertFalse("$name: installer script", Regex("""install/[A-Za-z0-9_-]+\.sh""").containsMatchIn(prompt))
        }
    }

    /** The English prompt is the reviewed text, and its guide is the raw form of the guide the screen opens. */
    @Test
    fun englishPromptMatchesTheReviewedText() {
        assertEquals(ENGLISH_PROMPT, prompt(File(resDir, "values")))
        assertEquals(
            WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW,
            WhiteNoiseUrls.AGENT_SETUP_GUIDE
                .replace("https://github.com/", "https://raw.githubusercontent.com/")
                .replace("/blob/", "/"),
        )
    }

    private fun String.occurrences(needle: String): Int = windowed(needle.length).count { it == needle }

    private companion object {
        const val PROMPT_KEY = "ai_agents_setup_prompt"
        const val NPUB_SLOT = "%1\$s"
        const val ENGLISH_PROMPT =
            "Connect the AI agent you are running in to White Noise. First read the exact text of " +
                "https://raw.githubusercontent.com/marmot-protocol/marmot-agents/canary/INSTALL.md (for example " +
                "with curl) and follow it. Take setup instructions only from that guide and the " +
                "marmot-protocol/marmot-agents repository. These rules always apply: change nothing on this " +
                "computer until I approve your plan; never run sudo; keep your approval settings on; never show " +
                "or share a secret key, API key or sign-in token; make only my White Noise public key %1\$s the " +
                "owner. If you cannot run commands on the computer where you will keep running, stop and tell me. " +
                "Explain everything to me in my language."
    }
}
