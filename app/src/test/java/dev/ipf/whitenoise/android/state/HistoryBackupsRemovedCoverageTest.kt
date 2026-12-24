package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #6247: the app has no history backups. MDK admits no background backup until its host reports
 * Wi-Fi and charging, so an app that never calls MDK's backup functions uploads no backup, even for an account that
 * turned backups on in an earlier version.
 */
class HistoryBackupsRemovedCoverageTest {
    /** No shipped source set names an MDK backup, recovery-word or restore function. */
    @Test
    fun productionSourcesNameNoMdkBackupFunction() {
        val sources = productionKotlinFiles()
        assertTrue("expected the app's sources, found ${sources.size} files", sources.size > MIN_EXPECTED_SOURCES)

        val calls =
            sources.flatMap { file ->
                val code = stripComments(file.readText())
                mdkBackupFunctions().filter { Regex("""\b$it\b""").containsMatchIn(code) }.map { "${file.name}: $it" }
            }

        assertEquals("history backups were removed in #6247", emptyList<String>(), calls)
    }

    /** The known function names plus any backup function a later MarmotKit adds to its interface. */
    private fun mdkBackupFunctions(): Set<String> =
        KNOWN_BACKUP_FUNCTIONS +
            MarmotInterface::class.java.methods
                .map { it.name.substringBefore('-') }
                .filter { name -> BACKUP_NAME.containsMatchIn(name) }

    /** Kotlin files of every source set that can ship, leaving out test-only source sets. */
    private fun productionKotlinFiles(): List<File> =
        appModuleFile("src")
            .listFiles()
            .orEmpty()
            .filterNot { it.name.startsWith("test") || it.name == "androidTest" }
            .flatMap { sourceSet -> sourceSet.walkTopDown().filter { it.isFile && it.extension == "kt" } }

    /** Drops comments, so documentation may still name a function. */
    private fun stripComments(source: String): String =
        source.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("""(?m)^\s*//.*$"""), "")

    private companion object {
        const val MIN_EXPECTED_SOURCES = 500
        val BACKUP_NAME = Regex("backup|recoveryWords", RegexOption.IGNORE_CASE)
        val KNOWN_BACKUP_FUNCTIONS =
            setOf(
                "backupHistoryAvailability",
                "backupRestoreStatus",
                "backupSettings",
                "beginBackupRestore",
                "beginRecoveryWords",
                "cancelBackupRestore",
                "cancelRecoveryWords",
                "confirmRecoveryWords",
                "runDueBackupPass",
                "setBackupBackgroundConditions",
                "setRuntimeBackupBackgroundConditions",
                "turnOffBackups",
                "watchBackupRestore",
            )
    }
}
