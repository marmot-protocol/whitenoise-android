package dev.ipf.whitenoise.android

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** One invariant registration with a repository-relative test path. */
internal data class InvariantGateRow(
    val name: String,
    val path: String,
    val invariant: String,
    val owner: String,
    val location: String,
)

internal const val INVARIANT_GATE_REGISTRY_PATH = "docs/invariant-gates.md"
internal const val INVARIANT_GATE_RECORD_DIRECTORY = "docs/invariant-gates"
private const val REGISTRY_START = "<!-- invariant-gates:start -->"
private const val REGISTRY_END = "<!-- invariant-gates:end -->"
private const val COVERAGE_TEST_SUFFIX = "CoverageTest.kt"
private const val REGISTRY_COLUMNS = 3
private val gateCell = Regex("""^\[`([A-Za-z0-9_]+)`]\(\.\./([^)\s]+)\)$""")
private val recordName = Regex("""([A-Za-z0-9_]+)\.md""")
private val recordContents =
    Regex(
        """# ([A-Za-z0-9_]+)\n\n\[Test\]\(\.\./\.\./([^)\s]+)\)\n\n## Invariant\n\n([\s\S]+?)""" +
            """\n\n## Owning primitive or boundary\n\n([\s\S]+)""",
    )
private val skippedDirectories = setOf("build", "node_modules")
private val gateRoots = listOf("app/src/test/", "app/src/androidTest/")

/**
 * Parses the marked registry table into rows, failing on any malformed row so a typo cannot silently
 * unregister a gate. Gate links are relative to `docs/`, and the returned paths are repository-relative.
 */
internal fun parseInvariantGateRegistry(markdown: String): List<InvariantGateRow> {
    val lines = markdown.lines()
    val start = lines.indexOf(REGISTRY_START)
    val end = lines.indexOf(REGISTRY_END)
    require(start >= 0 && end > start) { "registry must sit between $REGISTRY_START and $REGISTRY_END" }
    return lines
        .withIndex()
        .toList()
        .subList(start + 1, end)
        .filter { (_, text) -> text.isNotBlank() && !text.startsWith("| Gate |") && !text.startsWith("| ---") }
        .map { (index, text) -> parseRegistryRow(text, line = index + 1) }
}

/** Parses one `| [`Name`](../path) | invariant | owner |` table row reported at its one-based [line]. */
private fun parseRegistryRow(
    text: String,
    line: Int,
): InvariantGateRow {
    val cells =
        text
            .trim()
            .removePrefix("|")
            .removeSuffix("|")
            .split(" | ")
            .map(String::trim)
    require(cells.size == REGISTRY_COLUMNS) { "line $line: expected $REGISTRY_COLUMNS cells, found ${cells.size}" }
    val gate =
        gateCell.matchEntire(cells[0])
            ?: error("line $line: gate cell must be [`Name`](../path), got ${cells[0]}")
    return InvariantGateRow(
        name = gate.groupValues[1],
        path = gate.groupValues[2],
        invariant = cells[1],
        owner = cells[2],
        location = "line $line",
    )
}

/** Reads the current records and any legacy table carried by an older checkout. */
internal fun loadInvariantGateRegistry(root: File): List<InvariantGateRow> {
    val guide = File(root, INVARIANT_GATE_REGISTRY_PATH).readText()
    val legacy =
        if (REGISTRY_START in guide || REGISTRY_END in guide) {
            parseInvariantGateRegistry(guide)
        } else {
            emptyList()
        }
    val legacyNames = legacy.map { it.name }
    require(legacyNames == legacyNames.sorted()) { "legacy registry rows must stay sorted" }
    val directory = File(root, INVARIANT_GATE_RECORD_DIRECTORY)
    if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return legacy
    require(Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) { "invalid gate record directory" }
    val records = checkNotNull(directory.listFiles()) { "could not read gate records" }
    return legacy +
        records.sortedBy { it.name }.map { record ->
            require(Files.isRegularFile(record.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "invalid gate record ${record.name}"
            }
            parseInvariantGateRecord(record.name, record.readText())
        }
}

/** Parses the same one-test document format as the hosted PR checker. */
internal fun parseInvariantGateRecord(
    filename: String,
    markdown: String,
): InvariantGateRow {
    val location = "$INVARIANT_GATE_RECORD_DIRECTORY/$filename"
    val name = recordName.matchEntire(filename)?.groupValues?.get(1)
    val fields = recordContents.matchEntire(markdown.replace("\r\n", "\n").replace('\r', '\n').trimEnd())?.groupValues
    require(name != null && fields != null && name == fields[1]) { "$location: invalid invariant gate name or format" }
    return InvariantGateRow(name, fields[2], fields[3], fields[4], location)
}

/**
 * Returns every consistency violation between [rows] and the discovered `*CoverageTest.kt` paths in
 * [coverageTests]. [exists] answers whether a repository-relative path is present on disk.
 */
internal fun invariantGateRegistryErrors(
    rows: List<InvariantGateRow>,
    coverageTests: Set<String>,
    exists: (String) -> Boolean,
): List<String> {
    val duplicateNames = rows.groupBy { it.name }.filterValues { it.size > 1 }.keys
    val duplicatePaths = rows.groupBy { it.path }.filterValues { it.size > 1 }.keys
    val unregistered = coverageTests - rows.map { it.path }.toSet()
    return duplicateNames.map { "duplicate registry entry for gate $it" } +
        duplicatePaths.map { "duplicate registry entry for path $it" } +
        rows.mapNotNull { row -> row.rowError(exists)?.let { "${row.location}: $it" } } +
        unregistered.sorted().map {
            "unregistered coverage test $it, add a record under $INVARIANT_GATE_RECORD_DIRECTORY"
        }
}

/**
 * Returns the first problem local to this row — a path outside a test source set, a missing file, a name mismatch
 * or a blank cell — or null.
 */
private fun InvariantGateRow.rowError(exists: (String) -> Boolean): String? =
    when {
        !isTestSourcePath(path) -> "$path must be a Kotlin test under app/src/test or app/src/androidTest"
        !exists(path) -> "registered test $path does not exist"
        File(path).name != "$name.kt" -> "$name does not match its file $path"
        invariant.isBlank() || owner.isBlank() -> "$name needs an invariant and an owner"
        else -> null
    }

/**
 * True when [path] is a Kotlin file under a test source set with no `..` segment, so production code, tooling and
 * escaped paths can never be registered as gates. Mirrors `isTestSourcePath` in `check-invariant-gate.js`.
 */
private fun isTestSourcePath(p: String) = gateRoots.any(p::startsWith) && p.endsWith(".kt") && ".." !in p.split('/')

/** Finds every `*CoverageTest.kt` under [root], skipping hidden and generated directories, as relative paths. */
internal fun discoverCoverageTests(root: File): Set<String> =
    root
        .walkTopDown()
        .onEnter { it == root || (!it.name.startsWith(".") && it.name !in skippedDirectories) }
        .filter { it.isFile && it.name.endsWith(COVERAGE_TEST_SUFFIX) }
        .map { it.relativeTo(root).invariantSeparatorsPath }
        .toSet()

/** Resolves the repository root from either the app-module or repository test working directory. */
internal fun invariantGateRepositoryRoot(): File =
    listOf(File(".."), File("."))
        .map(File::getCanonicalFile)
        .first { File(it, INVARIANT_GATE_REGISTRY_PATH).isFile }
