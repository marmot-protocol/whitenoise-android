package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.mainKotlinFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every production picture decode names its worker domain (#3373). The avatar loader and the generic picture rows
 * fall back to a single-use worker, which is safe but slow, so a call that relies on the fallback is a missed
 * domain: a kind-0 picture names the public profiles, and a group's URL picture names its presentation's domain.
 */
class PictureDomainCoverageTest {
    /** Each avatar-loader call passes its domain, as the argument after the URL and any target width. */
    @Test
    fun avatarLoaderCallsNameTheirDomain() {
        val required = mapOf("load" to 2, "loadBitmap" to 2, "preWarm" to 2, "loadBanner" to 3, "retryBanner" to 3)
        val patterns =
            required.map { (name, count) -> Regex("""(?<![A-Za-z0-9_])AvatarImageLoader\s*\.\s*$name\(""") to count }
        val calls =
            mainSources.flatMap { file ->
                patterns.flatMap { (pattern, count) -> calls(file, pattern, "AvatarImageLoader").map { it to count } }
            }
        assertTrue("the scan found the loader's callers", calls.size > 10)
        val undeclared =
            calls.filter { (call, count) ->
                call.arguments.size < count && call.arguments.none { it.name == "domain" }
            }
        assertEquals("loader calls without a domain", emptyList<String>(), undeclared.map { it.first.location })
    }

    /**
     * Each call that can contact a picture's host names its permission, null where no chat has a say (#6279). A
     * download can wait for a long time, so one without a permission would still run after the user has left its chat.
     */
    @Test
    fun pictureDownloadsNameTheirPermission() {
        val loaders = listOf("AvatarImageLoader", "GroupAvatarImageLoader", "PrivateContactAvatarLoader")
        val downloads = "(load|loadBanner|loadBitmap|fetchBytes|preWarm)"
        val patterns = loaders.associateWith { Regex("""(?<![A-Za-z0-9_])$it\s*\.\s*$downloads\(""") }
        val calls =
            mainSources.flatMap { file -> patterns.flatMap { (loader, pattern) -> calls(file, pattern, loader) } }
        assertTrue("the scan found the loaders' callers", calls.size > 15)
        val undeclared = calls.filter { call -> call.arguments.none { it.name == "allowRemoteFetch" } }
        assertEquals("downloads without a permission", emptyList<String>(), undeclared.map { it.location })
    }

    /** The same for the pictures MDK downloads itself. A caller that only reads what MDK stores needs none. */
    @Test
    fun picturesThatMdkDownloadsNameTheirPermission() {
        val declared = """(?<!fun WhiteNoiseAppState\.)(?<![A-Za-z0-9_])"""
        val patterns = listOf("durableAvatar", "requestAvatars").associateWith { Regex("$declared$it\\(") }
        val calls =
            mainSources.flatMap { file -> patterns.flatMap { (literal, pattern) -> calls(file, pattern, literal) } }
        assertTrue("the scan found the callers", calls.size > 5)
        val undeclared =
            calls.filter { call ->
                call.arguments.none { it.value == "mayRequest" || it.name == "mayRequest" } &&
                    call.arguments.none { it.name == "acquireMissing" && it.value == "false" }
            }
        assertEquals("downloads by MDK without a permission", emptyList<String>(), undeclared.map { it.location })
    }

    /**
     * The chats decide about every person's picture unless a place opts out (#6279), so each opt-out is named here with
     * its reason. A new one fails until somebody has checked that no chat has a say there.
     */
    @Test
    fun onlyReviewedPlacesLoadPicturesWhateverTheChatsSay() {
        val optOut =
            Regex(
                """allowRemoteFetch\s*=\s*null\b|LocalPicturePermission\s+provides\s+null\b|""" +
                    """(?<![\[A-Za-z0-9_.])LookedUpPictures\b|(?<!Applied)\bpermission\s*=\s*null\b""",
            )
        val found =
            mainSources
                .filter { file ->
                    val code = file.text.lineSequence().filterNot { it.startsWith("import ") }
                    ("Picture" in file.text || "Avatar" in file.text) && code.any(optOut::containsMatchIn)
                }.map { it.name }
        assertEquals("places that ask no chat", reviewedOptOuts.keys.sorted(), found.sorted())
    }

    /**
     * Each picker row for a person that is given a picture also names whose permission it follows. The surface a picker
     * opens over can be a joined chat, which says nothing about the people of other chats.
     */
    @Test
    fun personPickerRowsNameTheirPermission() {
        val row = Regex("""(?<![A-Za-z0-9_])WhiteNoisePickerItem\s*\.\s*person\(""")
        val rows =
            mainSources
                .flatMap { file -> calls(file, row, "WhiteNoisePickerItem") }
                .filter { call -> call.arguments.any { it.name == "avatarUrl" } }
        assertTrue("the scan found the picker rows with a picture", rows.size > 1)
        val undeclared = rows.filter { call -> call.arguments.none { it.name == "pictures" } }
        assertEquals("picker rows without a permission", emptyList<String>(), undeclared.map { it.location })
    }

    /**
     * Each production photo-editor inspection, preview and render names its worker domain: its draft's shared outgoing
     * domain, or single-use for an identity or contact picture. The renderer's single-use default is never relied on.
     */
    @Test
    fun editorRendererCallsNameTheirDomain() {
        val required = mapOf("inspect" to 2, "decodePreview" to 2, "render" to 4)
        val receiver = """(?<![A-Za-z0-9_])(renderer|PhotoEditorRenderer\(\))"""
        val patterns = required.map { (name, count) -> Regex("""$receiver\s*\.\s*$name\(""") to count }
        val calls =
            mainSources.flatMap { file ->
                // Both receivers spell "enderer"; a file without it has no renderer call.
                patterns.flatMap { (pattern, count) -> calls(file, pattern, "enderer").map { it to count } }
            }
        assertTrue("the scan found the renderer's callers", calls.size >= MIN_RENDERER_CALLS)
        val undeclared =
            calls.filter { (call, count) ->
                call.arguments.size < count && call.arguments.none { it.name == "domain" }
            }
        assertEquals("renderer calls without a domain", emptyList<String>(), undeclared.map { it.first.location })
    }

    /**
     * Every outgoing domain is made by `MediaTrustDomain.outgoing`, which production code calls only from
     * `OutgoingDraftRegistry`, the one place that maps each pick to the shared worker of the draft it belongs to. No
     * preview, staging, editor, thumbhash or poster decode can then name another draft's worker.
     */
    @Test
    fun outgoingDomainsAreMadeOnlyByTheirDraftPolicy() {
        val construction = Regex("""(?<![A-Za-z0-9_])Outgoing\s*\(""")
        val factory = Regex("""MediaTrustDomain\s*\.\s*outgoing\s*\(""")
        var policyCalls = 0
        val outside =
            mainSources.flatMap { file ->
                val text = file.text
                val made =
                    construction
                        .findAll(if ("Outgoing" in text) text else "")
                        .filterNot { text.substring(maxOf(0, it.range.first - 6), it.range.first) == "class " }
                        .filterNot {
                            file.name == "MediaTrustDomain.kt" && inside(text, it.range.first, "fun outgoing(")
                        }
                val called =
                    factory.findAll(if ("MediaTrustDomain" in text) text else "").filterNot {
                        val policy = file.name == OUTGOING_POLICY
                        if (policy) policyCalls++
                        policy
                    }
                (made + called).map { "${file.name}:${lineOf(text, it.range.first)}" }.toList()
            }
        assertEquals("outgoing domains made outside the draft policy", emptyList<String>(), outside)
        assertTrue("the draft policy makes the outgoing domain", policyCalls > 0)
    }

    /** Whether [offset] lies in the body of the function [declaration] starts, up to the next declaration. */
    private fun inside(
        text: String,
        offset: Int,
        declaration: String,
    ): Boolean {
        val start = text.indexOf(declaration)
        val end = text.indexOf("fun ", start + declaration.length)
        return start in 0..offset && offset < end
    }

    /** No production code passes a decoding avatar-loader function by reference, which could only use the default. */
    @Test
    fun avatarLoaderIsNeverPassedByReference() {
        val reference =
            Regex("""(?<![A-Za-z0-9_])AvatarImageLoader\s*::\s*(load|loadBanner|retryBanner|preWarm|loadBitmap)\b""")
        val references =
            mainSources.flatMap { file ->
                val text = file.text
                reference.findAll(if ("AvatarImageLoader" in text) text else "").map { match ->
                    "${file.name}:${lineOf(text, match.range.first)}"
                }
            }
        assertEquals("loader references that rely on the default domain", emptyList<String>(), references)
    }

    /** Each generic Avatar, PersonRow or group header given a picture URL names that picture's domain. */
    @Test
    fun genericPictureRowsNameTheirDomain() {
        val rows =
            listOf(
                Row(
                    Regex("""(?<![A-Za-z0-9_])Avatar\("""),
                    literal = "Avatar(",
                    url = "pictureUrl",
                    domain = "pictureDomain",
                    urlPosition = 3,
                ),
                Row(
                    Regex("""(?<![A-Za-z0-9_])PersonRow\("""),
                    literal = "PersonRow(",
                    url = "avatarUrl",
                    domain = "avatarDomain",
                    urlPosition = 3,
                ),
                Row(
                    Regex("""(?<![A-Za-z0-9_])GroupDetailsHeader\("""),
                    literal = "GroupDetailsHeader(",
                    url = "pictureUrl",
                    domain = "pictureDomain",
                ),
            )
        val calls =
            mainSources.flatMap { file ->
                rows.flatMap { row -> calls(file, row.pattern, row.literal).map { it to row } }
            }
        assertTrue("the scan found the generic rows", calls.size > 30)
        val undeclared =
            calls.filter { (call, row) ->
                val named = call.arguments.firstOrNull { it.name == row.url }
                val positional = row.urlPosition?.let { call.arguments.getOrNull(it) }?.takeIf { it.name == null }
                val url = named ?: positional
                url != null && url.value != "null" && call.arguments.none { it.name == row.domain }
            }
        assertEquals("picture rows without a domain", emptyList<String>(), undeclared.map { it.first.location })
    }

    /** One generic picture row: its call pattern, a literal every match holds, and its URL and domain parameters. */
    private data class Row(
        val pattern: Regex,
        val literal: String,
        val url: String,
        val domain: String,
        val urlPosition: Int? = null,
    )

    /** One call site: where it is and its top-level arguments. */
    private data class Call(
        val location: String,
        val arguments: List<Argument>,
    )

    /** One top-level argument, with its parameter name when it is passed by name. */
    private data class Argument(
        val name: String?,
        val value: String,
    )

    /**
     * Every call matching [pattern] in [file], skipping declarations, with its top-level arguments. Every match
     * contains [literal], so a file without it is skipped without running the pattern.
     */
    private fun calls(
        file: SourceFile,
        pattern: Regex,
        literal: String,
    ): List<Call> {
        val text = file.text
        if (literal !in text) return emptyList()
        return pattern
            .findAll(text)
            .filterNot { text.substring(maxOf(0, it.range.first - 4), it.range.first) == "fun " }
            .map { match ->
                val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                Call("${file.name}:$line", arguments(text, match.range.last + 1))
            }.toList()
    }

    /** Splits the argument list that opens just before [start] at top-level commas, skipping strings and comments. */
    private fun arguments(
        text: String,
        start: Int,
    ): List<Argument> {
        val parts = mutableListOf<String>()
        var depth = 0
        var partStart = start
        var index = start
        var closed = false
        while (index < text.length && !closed) {
            val skipped = literalEnd(text, index)
            val char = text[index]
            when {
                skipped > index -> index = skipped - 1
                char == ')' && depth == 0 -> closed = true
                char == ',' && depth == 0 -> {
                    parts += text.substring(partStart, index)
                    partStart = index + 1
                }
                else -> depth += depthChange(char)
            }
            if (closed) parts += text.substring(partStart, index)
            index++
        }
        val comments = Regex("""//[^\n]*|/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        return parts.map { comments.replace(it, "").trim() }.filter(String::isNotEmpty).map { part ->
            val named = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*=(?!=)\s*(.*)$""", RegexOption.DOT_MATCHES_ALL).find(part)
            if (named == null) Argument(null, part) else Argument(named.groupValues[1], named.groupValues[2].trim())
        }
    }

    /** One for an opening bracket, minus one for a closing one, otherwise zero. */
    private fun depthChange(char: Char): Int =
        when (char) {
            '(', '[', '{' -> 1
            ')', ']', '}' -> -1
            else -> 0
        }

    /** The index just past a string literal or comment that starts at [index], or [index] when none does. */
    private fun literalEnd(
        text: String,
        index: Int,
    ): Int =
        when {
            text.startsWith("//", index) -> text.indexOf('\n', index).let { if (it < 0) text.length else it }
            text.startsWith("/*", index) -> text.indexOf("*/", index).let { if (it < 0) text.length else it + 2 }
            text[index] == '"' -> stringEnd(text, index)
            else -> index
        }

    /** The index just past the string literal whose opening quote is at [index], honouring escapes. */
    private fun stringEnd(
        text: String,
        index: Int,
    ): Int {
        var at = index + 1
        while (at < text.length && text[at] != '"') at += if (text[at] == '\\') 2 else 1
        return minOf(at + 1, text.length)
    }

    /** The one-based line of [offset] in [text]. */
    private fun lineOf(
        text: String,
        offset: Int,
    ): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** One main source file's name and text, read once for every scan in this class. */
    private class SourceFile(
        val name: String,
        val text: String,
    )

    private companion object {
        /** The app's main sources, from either the module or the repository root. */
        val mainSources: List<SourceFile> by lazy {
            mainKotlinFiles().map { SourceFile(it.name, it.readText()) }
        }

        /** Every file that may load a picture without asking a chat, with the reason. */
        val reviewedOptOuts =
            mapOf(
                "AvatarImageLoader.kt" to "loads a linked image again after the user tapped Retry",
                "ChatListIdentifierResult.kt" to "shows the person whose key or address the user typed",
                "ChatPicturePermission.kt" to "draws the row of someone the user looked up",
                "ChatPictures.kt" to "opens the profile of someone the user looked up",
                "EditedProfileImages.kt" to "shows the user's own profile while they edit it",
                "GroupAvatarImageLoader.kt" to "has a short form that only tests use",
                "GroupImageSearch.kt" to "shows the address the user picked in an image search",
                "PeopleFromChats.kt" to "defines the permission of people found by a lookup",
                "ProfileEditContent.kt" to "shows the user's own profile while they edit it",
                "ProfileImageFetch.kt" to "runs after the loader has asked everyone who waits",
                "WebImageLoader.kt" to "shows the results of an image search the user started",
            )

        /** The file whose registry maps a pick to its draft's outgoing domain. */
        const val OUTGOING_POLICY = "OutgoingDraftRegistry.kt"
        const val MIN_RENDERER_CALLS = 8
    }
}
