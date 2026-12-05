package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.chatsControllerSource
import dev.ipf.whitenoise.android.conversationControllerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MainThreadConfinementCoverageTest {
    @Test
    fun mediaLruAccessIsPrivateAndGuardedAtTheNarrowBoundary() {
        val source = appStateSource().readText()

        assertTrue("the non-thread-safe plaintext LRU must not be exposed", "private val mediaPlaintextCache" in source)
        assertTrue("the non-thread-safe thumbnail LRU must not be exposed", "private val mediaThumbnailCache" in source)

        mapOf(
            "cachedMediaPlaintext" to "mediaPlaintextCache.get",
            "cacheMediaPlaintext" to "mediaPlaintextCache.put",
            "cachedMediaThumbnail" to "mediaThumbnailCache.get",
            "cachedMediaThumbnailEntry" to "mediaThumbnailCache.get",
            "cacheMediaThumbnail" to "mediaThumbnailCache.put",
            "trimPresentationMemory" to "mediaPlaintextCache.trimToSize",
            "retainMediaThumbnail" to "mediaThumbnailHolds.getOrPut",
            "removeMediaMemoryCacheEntry" to "mediaPlaintextCache.remove",
            "clearInMemoryMediaCaches" to "mediaPlaintextCache.clear",
        ).forEach { (functionName, mutation) ->
            assertGuardPrecedesMutation(source.functionSection(functionName), functionName, mutation)
        }
        assertGuardPrecedesMutation(
            source.functionSection("removeMediaMemoryCacheEntry"),
            "removeMediaMemoryCacheEntry",
            "mediaThumbnailCache.remove",
        )
        assertGuardPrecedesMutation(
            source.functionSection("clearInMemoryMediaCaches"),
            "clearInMemoryMediaCaches",
            "mediaThumbnailCache.clear",
        )
    }

    @Test
    fun controllerMediaPathsUseTheGuardedAppStateBoundary() {
        val source = controllerSources()

        assertFalse(
            "controllers must not bypass the guarded plaintext LRU boundary",
            Regex("""appState\.mediaPlaintextCache\b""").containsMatchIn(source),
        )
        assertFalse(
            "controllers must not bypass the guarded thumbnail LRU boundary",
            Regex("""appState\.mediaThumbnailCache\b""").containsMatchIn(source),
        )

        mapOf(
            "performMediaUpload" to listOf("cacheUploadedAttachment", "cacheMediaThumbnail"),
            "evictExpiredMediaCaches" to listOf("removeMediaMemoryCacheEntry"),
            "hasCachedAttachment" to listOf("cachedMediaPlaintext"),
            "evictCachedAttachment" to listOf("removeMediaMemoryCacheEntry"),
            "thumbnailFor" to listOf("cachedMediaThumbnail"),
            "thumbnailEntryFor" to listOf("cachedMediaThumbnailEntry"),
            "cacheThumbnail" to listOf("cacheMediaThumbnail"),
            "handoffOwnMediaCacheOnReconcile" to listOf("cacheUploadedAttachment", "cacheMediaThumbnail"),
        ).forEach { (functionName, guardedCalls) ->
            val moved =
                functionName in setOf("hasCachedAttachment", "thumbnailFor", "thumbnailEntryFor", "cacheThumbnail")
            val body =
                if (moved) source.attachmentPresentationFunction(functionName) else source.functionSection(functionName)
            guardedCalls.forEach { guardedCall ->
                assertTrue("$functionName must route through $guardedCall", guardedCall in body)
            }
        }
        val ownSend = appStateSource().readText().functionSection("cacheUploadedAttachment")
        assertTrue("own-send publication must retain the guarded L1 boundary", "cacheMediaPlaintext(" in ownSend)
        assertTrue("own-send publication must keep disk writes off Main", "withContext(Dispatchers.IO)" in ownSend)
        assertTrue(
            "downloadAttachment must use the shared guarded AppState boundary",
            "downloadAttachmentPlaintext" in source.attachmentPresentationFunction("downloadAttachment"),
        )

        val eviction = source.functionSection("removeMediaMemoryCacheKeys")
        assertTrue("L1 eviction must dispatch before touching the caches", "withContext(dispatcher)" in eviction)
        assertTrue("both L1 tiers must be removed through one guarded boundary", "cacheKeys.forEach(removeEntry)" in eviction)

        assertFalse(
            "cache availability must not retain one sticky entry per attachment",
            "attachmentCacheAvailability" in source,
        )
    }

    @Test
    fun mixedMediaPathsConfineL1ToMainAndKeepSlowWorkOffMain() {
        val source = controllerSources()

        listOf("evictExpiredMediaCaches", "evictCachedAttachment").forEach { functionName ->
            val body = source.functionSection(functionName)
            assertTrue("$functionName must remove L1 entries on Main", "Dispatchers.Main.immediate" in body)
            assertTrue("$functionName must keep L2 removal on IO", "Dispatchers.IO" in body)
        }

        val appState = appStateSource().readText()
        val downloads = sourceFile("AppAttachmentDownloads.kt").readText()
        val resolver = sourceFile("AttachmentPlaintextResolver.kt").readText()
        val download = resolver.functionSection("downloadAttachmentPlaintextSource")
        assertTrue(
            "downloadAttachmentPlaintext must dispatch caller-context L1 operations to Main",
            Regex("""withContext\(Dispatchers\.Main\.immediate\)""").findAll(download).count() >= 2,
        )
        val diskLoad = resolver.functionSection("loadAttachmentDiskPlaintext")
        assertTrue("downloadAttachmentPlaintext must keep disk access on IO", "withContext(Dispatchers.IO)" in diskLoad)
        assertTrue(
            "memoized download publication must run on the main-confined mutation scope",
            "mutationsScope.async" in downloads.functionSection("memoizedDownload"),
        )
        assertTrue(
            "AppState must forward memoizedDownload to the downloads owner",
            "downloads.memoizedDownload(" in appState.functionSection("memoizedDownload"),
        )

        val decode = source.functionSection("decodeMediaThumbnailOffMain")
        assertTrue("thumbnail decoding must stay on Default", "withContext(Dispatchers.Default)" in decode)
    }

    /** Work proportional to the full reader document must dispatch before composition consumes its result. */
    @Test
    fun largeReaderAnnotationAndSentenceChoicesStayOffMain() {
        val reader = sourceFile("ReaderTextSelection.kt", "ui/conversation/messages").readText()
        val annotation = reader.functionSection("rememberReaderAnnotation")
        assertTrue(
            "only bounded reader text may annotate on the caller thread",
            "text.length <= INLINE_READER_ANNOTATION_LIMIT" in annotation,
        )
        assertTrue(
            "larger reader text must annotate on Default",
            "withContext(Dispatchers.Default) { EmojiShortcodes.annotate(" in annotation,
        )

        val actions = sourceFile("TtsSentenceAccessibility.kt", "ui").readText()
        val readerActions = actions.functionSection("readerTtsSentenceAccessibilityActions")
        assertTrue(
            "the reader must resolve its speech choices on Default",
            "withContext(Dispatchers.Default) { owner.choices(" in readerActions,
        )
    }

    @Test
    fun profilePublicationAndCacheClearsAssertBeforeComposeMutation() {
        val source = appStateSource().readText() + profilePresentationsSource().readText()

        mapOf(
            "applyProfilePresentation" to "profilePresentations.put",
            "notifyProfilesChanged" to "profilePresentations.clear",
            "clearCrossAccountCaches" to "accountScopedCaches.clearAll",
        ).forEach { (functionName, mutation) ->
            assertGuardPrecedesMutation(source.functionSection(functionName), functionName, mutation)
        }
        assertGuardPrecedesMutation(
            source.functionSection("applyProfilePresentation"),
            "applyProfilePresentation",
            "userProfiles.put",
        )
    }

    @Test
    fun intentionallyOffMainReadsRemainOutsideTheAssertionBoundary() {
        val source = appStateSource().readText()
        val networkRegistration =
            sourceFile("AppNetworkConnectivity.kt").readText().functionSection("registerActiveNetworkListener")
        assertFalse("ConnectivityManager Binder work intentionally runs off-main", "assertMainThread" in networkRegistration)

        val profiles = profilePresentationsSource().readText()
        val materialization = profiles.functionSection("materializeProfileLocally")
        assertFalse("profile FFI reads intentionally run off-main", "assertMainThread" in materialization)
        assertTrue(
            "profile materialization must delegate to the shared persisted-profile reader",
            "loadAccountSwitchProfileSeed" in materialization,
        )
        assertTrue("profile publication must resume on Main", "withContext(Dispatchers.Main.immediate)" in materialization)
        assertTrue(
            "materialization must publish through the account-switch seed boundary",
            "applyAccountSwitchProfileSeed" in materialization,
        )

        val seedPublication = profiles.functionSection("applyAccountSwitchProfileSeed")
        assertTrue(
            "the account-switch seed boundary must route to the guarded presentation helper",
            "applyProfilePresentation" in seedPublication,
        )

        val persistedProfileRead = profiles.functionSection("loadAccountSwitchProfileSeed")
        assertFalse("persisted profile reads intentionally run off-main", "assertMainThread" in persistedProfileRead)
        assertTrue("persisted profile reads must stay on marmotIo", "marmotIo" in persistedProfileRead)

        val refresh = profiles.functionSection("refreshProfile")
        assertTrue("profile refresh reads must stay on marmotIo", "marmotIo" in refresh)
        assertTrue("profile refresh publication must resume on Main", "withContext(Dispatchers.Main.immediate)" in refresh)
    }

    private fun assertGuardPrecedesMutation(
        body: String,
        functionName: String,
        mutation: String,
    ) {
        val guardIndex = body.indexOf("assertMainThread")
        val mutationIndex = body.indexOf(mutation)
        assertTrue("$functionName must contain an assertMainThread tripwire", guardIndex >= 0)
        assertTrue("$functionName must contain $mutation", mutationIndex >= 0)
        assertTrue("$functionName must assert before $mutation", guardIndex < mutationIndex)
    }

    /** Extracts a named member or extension function body from Kotlin source text. */
    private fun String.functionSection(functionName: String): String {
        val declaration =
            Regex("""\bfun\s+(?:\w+\.)?${Regex.escape(functionName)}\s*\(""")
                .find(this)
                ?: error("Missing function $functionName")
        val nextFunction =
            Regex(
                """\n\s*(?:(?:private|internal|public|protected)\s+)?""" +
                    """(?:(?:suspend|inline|operator|override)\s+)*fun\s+(?:\w+\.)?\w+\s*\(""",
            )
        val nextDeclaration =
            nextFunction
                .find(this, declaration.range.last + 1)
                ?.range
                ?.first
                ?: length
        return substring(declaration.range.first, nextDeclaration)
    }

    /** Requires both the facade's delegation and the extracted owner's guarded cache access. */
    private fun String.attachmentPresentationFunction(functionName: String): String {
        val facade = functionSection(functionName)
        assertTrue(
            "$functionName must delegate to the attachment presentation owner",
            "attachmentPresentation.$functionName(" in facade,
        )
        return sourceFile("ConversationAttachmentPresentation.kt").readText().functionSection(functionName)
    }

    private fun appStateSource(): File = sourceFile("AppState.kt")

    private fun profilePresentationsSource(): File = sourceFile("AppProfilePresentations.kt")

    /** Reads every source file that contributes attachment-cache behavior to conversation controllers. */
    private fun controllerSources(): String =
        listOf(
            chatsControllerSource(),
            conversationControllerSource(),
            sourceFile("AttachmentControllerCache.kt").readText(),
            sourceFile("ConversationAttachmentPresentation.kt").readText(),
        ).joinToString(separator = "\n")

    private fun sourceFile(
        name: String,
        packagePath: String = "state",
    ): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$packagePath/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$packagePath/$name"),
        ).firstOrNull(File::exists)
            ?: error("Missing $name source file")
}
