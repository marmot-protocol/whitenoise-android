package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Pi connector copy exists in every shipped locale and keeps the installer commands intact. */
class AgentPiConnectorStringsTest {
    private val resDir = listOf(File("src/main/res"), File("app/src/main/res")).first { it.exists() }

    private fun piFiles(): List<File> =
        resDir
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values") }
            .filter { File(it, "strings.xml").exists() && it.name != "values-night" && it.name != "values-v31" }
            .map { File(it, "agent_pi_strings.xml") }

    /** Every locale that ships strings also ships the Pi subtitle and prompt. */
    @Test
    fun everyShippedLocaleHasThePiStrings() {
        val missing = piFiles().filterNot { it.exists() }
        assertTrue("Missing Pi connector strings: $missing", missing.isEmpty())
    }

    /** Each prompt links the installation guide once, keeps the commands and flags verbatim, and has one npub slot. */
    @Test
    fun everyPiPromptKeepsTheGuideCommandsAndPlaceholder() {
        piFiles().filter { it.exists() }.forEach { file ->
            val text = file.readText()
            val promptPattern =
                Regex("""name="agent_connector_pi_prompt">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            val prompt = promptPattern.find(text)?.groupValues?.get(1)
            assertTrue("${file.path}: missing prompt", prompt != null)
            val guide = "https://github.com/marmot-protocol/marmot-agents/blob/canary/README.md#installing-an-agent"
            assertEquals(file.path, 1, prompt!!.windowed(guide.length).count { it == guide })
            assertEquals(file.path, 1, prompt.windowed(NPUB_SLOT.length).count { it == NPUB_SLOT })
            listOf("install/pi.sh --from-source --owner", "--cwd", "--name", "canary", "--container").forEach {
                assertTrue("${file.path}: missing $it", prompt.contains(it))
            }
            assertTrue("${file.path}: legacy setup", !prompt.contains("github.com/marmot-protocol/mdk"))
        }
    }

    private companion object {
        const val NPUB_SLOT = "%1\$s"
    }
}
