package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.mainSourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.util.jar.JarFile
import java.util.regex.Pattern

/**
 * Invariant gate: Read Aloud's regular expressions neither recurse once per repetition of their input nor copy the
 * input once per match, on the JVM's regex engine or on Android's.
 *
 * Read Aloud reads whatever a message holds, up to the speakable-text cap, so two costs that grow faster than the text
 * are checked here.
 *
 * The JVM's engine recurses for every repetition of a group it may backtrack into, so a pattern such as
 * `(?:[.,][0-9]+)*` overflows the thread stack there on a long enough run. Android's engine does not recurse, but it
 * reads such runs faster with possessive groups too. The first test finds every [Regex] and [Pattern] the speech
 * package keeps by reflection, so a pattern added later is checked too, and drives each one over long runs of a
 * repeated separator on a thread with a small stack, where recursing once per repetition overflows within a few
 * hundred repetitions.
 *
 * Kotlin's [Regex.findAll] starts a new Matcher for each match, and on Android each Matcher keeps a native copy of the
 * whole input. The JVM's Matcher shares the input, so no JVM test can see that cost, and the second test instead keeps
 * the sources of Read Aloud, and the emoji scan the text file reader runs over a whole file (#6475), on [scanAll],
 * which uses one Matcher for the whole scan.
 */
class SpeechRegexCostCoverageTest {
    /** Verifies no speech-package pattern overflows a small stack on a long run of any repeated separator. */
    @Test
    fun noSpeechPatternRecursesOncePerRepetition() {
        val patterns = speechPackagePatterns()
        assertTrue("the reflection scan found only ${patterns.keys}", patterns.size >= MIN_PATTERN_COUNT)
        val runs = pumpedRuns()
        val recursive =
            onSmallStack {
                patterns.mapNotNull { (name, pattern) ->
                    runs.firstOrNull { run -> overflows(pattern, run.text) }?.let { run -> "$name on ${run.label}" }
                }
            }
        assertEquals("patterns that recurse once per repetition", emptyList<String>(), recursive)
    }

    /** Verifies no Read Aloud or emoji scan source uses Kotlin's findAll, which starts a Matcher for every match. */
    @Test
    fun readAloudSourcesScanTextWithOneMatcher() {
        val root = mainSourceFile()
        val sources = readAloudSources(root)
        val names = sources.map(File::getName)
        assertTrue("the source walk found only $names", REQUIRED_SOURCES.all(names::contains))
        val perMatchScans =
            sources.flatMap { file ->
                file.readLines().withIndex().mapNotNull { (index, line) ->
                    "${file.relativeTo(root).path}:${index + 1}".takeIf { perMatchScan.containsMatchIn(line) }
                }
            }
        assertEquals("Scans that start a Matcher per match, use scanAll", emptyList<String>(), perMatchScans)
    }

    /** The `audio/tts` tree, the speakable-text and passage files in `ui`, and the emoji shortcode scan. */
    private fun readAloudSources(root: File): List<File> {
        val audio = File(root, "audio/tts").walkTopDown()
        val ui =
            File(root, "ui")
                .walkTopDown()
                .filter { file -> READ_ALOUD_UI_PREFIXES.any(file.name::startsWith) }
        return (audio + ui).filter { it.isFile && it.extension == "kt" }.sortedBy(File::getPath).toList()
    }

    /** A long run of one repeated separator and body character after a prefix that a speech rule keys on. */
    private class PumpedRun(
        val label: String,
        val text: String,
    )

    /** Every prefix, separator and body combination, each repeated far past the small stack's recursion depth. */
    private fun pumpedRuns(): List<PumpedRun> =
        PREFIXES.flatMap { prefix ->
            SEPARATORS.flatMap { separator ->
                BODIES.map { body ->
                    val unit = "$separator$body"
                    PumpedRun("\"$prefix\" + \"$unit\" x $REPETITIONS", prefix + unit.repeat(REPETITIONS))
                }
            }
        }

    /** Tries [pattern] anchored at each of the first offsets and as a whole match, and reports a stack overflow. */
    private fun overflows(
        pattern: Pattern,
        text: String,
    ): Boolean =
        try {
            val matcher = pattern.matcher(text)
            for (start in 0 until START_OFFSETS) matcher.region(start, text.length).lookingAt()
            matcher.reset().matches()
            false
        } catch (_: StackOverflowError) {
            true
        }

    /** Every static [Regex] or [Pattern] field of a main-source class in the speech package, by owner and name. */
    private fun speechPackagePatterns(): Map<String, Pattern> {
        val anchor = SpokenForms::class.java
        val packagePath = anchor.packageName.replace('.', '/')
        val location = anchor.protectionDomain.codeSource.location
        val root = File(location.toURI())
        val fileNames =
            if (root.isDirectory) {
                File(root, packagePath).listFiles().orEmpty().map(File::getName)
            } else {
                JarFile(root).use { jar ->
                    jar
                        .entries()
                        .asSequence()
                        .map { it.name }
                        .filter { it.startsWith("$packagePath/") && '/' !in it.removePrefix("$packagePath/") }
                        .map { it.substringAfterLast('/') }
                        .toList()
                }
            }
        return fileNames
            .filter { it.endsWith(".class") }
            .map { Class.forName("${anchor.packageName}.${it.removeSuffix(".class")}", true, anchor.classLoader) }
            .flatMap { owner ->
                owner.declaredFields
                    .filter { Modifier.isStatic(it.modifiers) && it.type in patternTypes }
                    .map { field ->
                        field.isAccessible = true
                        val pattern =
                            when (val value = field.get(null)) {
                                is Regex -> value.toPattern()
                                else -> value as Pattern
                            }
                        "${owner.simpleName}.${field.name}" to pattern
                    }
            }.toMap()
    }

    /** Runs [block] on a thread with a small stack and returns its result, rethrowing anything it threw. */
    private fun <T> onSmallStack(block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(block) }, "speech-pattern-gate", SMALL_STACK_BYTES)
        thread.start()
        thread.join()
        return checkNotNull(result).getOrThrow()
    }

    private companion object {
        val patternTypes = setOf(Regex::class.java, Pattern::class.java)
        val perMatchScan = Regex("""\bfindAll\s*\(|::findAll\b""")
        val READ_ALOUD_UI_PREFIXES = listOf("MarkdownSpeakable", "Tts", "EmojiShortcodes")

        // One file from each place the walk covers, so a moved root fails the gate instead of scanning nothing.
        val REQUIRED_SOURCES =
            listOf(
                "SpokenForms.kt",
                "EmojiShortcodes.kt",
                "TtsWordTimingEstimate.kt",
                "MarkdownSpeakableMappedText.kt",
                "TtsPassageHighlight.kt",
            )
        val PREFIXES = listOf("", "1", "a", "$1", "v1", "0x1", "0b1", "├── a")
        val SEPARATORS = listOf(".", ",", "'", "’", "_", " ", "-", "–", "/", ":", "->", " -> ", "→")
        val BODIES = listOf("1", "a")

        // Recursing once per repetition overflows a 256 KiB stack after about 500 repetitions.
        const val SMALL_STACK_BYTES = 256L * 1024
        const val REPETITIONS = 4_000
        const val START_OFFSETS = 4

        // The package held 40 patterns when the gate was added, so a much smaller count means the scan broke.
        const val MIN_PATTERN_COUNT = 30
    }
}
