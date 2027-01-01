package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.chatsControllerSource
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.mainSourceFile
import org.junit.Assert.assertEquals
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
            "performMediaUpload" to listOf("seedUploadedMediaCache"),
            "seedUploadedMediaCache" to listOf("cacheUploadedAttachment", "cacheMediaThumbnail"),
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
        assertTrue("use the shared publisher", "publishRefresh(accountIdHex, owner, profile)" in refresh)
        val publisher = profiles.functionSection("publishRefresh")
        val main = publisher.indexOf("withContext(Dispatchers.Main.immediate)")
        val guard = publisher.indexOf("if (isCurrentRefresh(owner)) {")
        val apply = publisher.indexOf("applyProfilePresentation(")
        assertTrue("publish the current profile on Main", main >= 0 && guard > main && apply > guard)
    }

    /** Each widget store access hops to IO, except the blocking account cleanup that already runs there. */
    @Test
    fun widgetStoreAccessRunsOnIo() {
        val store = widgetSource("ConversationWidgetConfiguration.kt")
        assertTrue(
            "the store's one access gate must run on IO under the shared lock",
            "private suspend fun <T> offMain(op: () -> T): T = " +
                "withContext(Dispatchers.IO) { synchronized(mutationLock, op) }" in store,
        )
        listOf("read", "save", "remove").forEach { name ->
            assertTrue("$name must suspend so no caller can block on it", "suspend fun $name(" in store)
        }
        assertEquals(emptyList<String>(), widgetStoreAccessesOnCallerThread(store))
        val companion = "    companion object {"
        val bypass = store.replace(companion, "    fun peek() = store.readAll()\n\n$companion")
        assertEquals("a direct store read must be caught", listOf("peek"), widgetStoreAccessesOnCallerThread(bypass))
    }

    /** A refresh with no placed widget reads nothing, and one with no usable account never opens the widget store. */
    @Test
    fun widgetRefreshReadsNothingWithoutAPlacedWidgetOrAnAccount() {
        val refresh = widgetSource("ConversationWidgets.kt").functionBody("refresh")
        val noWidget = refresh.indexOf("if (ids.isEmpty()) {")
        val lookup = refresh.indexOf("availableAccounts(")
        val noAccount = refresh.indexOf("return@withContext", lookup)
        val store = refresh.indexOf("ConversationWidgetConfiguration(")
        assertTrue("an unplaced refresh must return before the account lookup", noWidget in 0 until lookup)
        assertTrue("a cold or locked refresh must return before opening the store", noAccount in lookup until store)
    }

    /**
     * #4905: every `AppWidgetManager` Binder call of a refresh runs off Main, and an unchanged widget is not pushed
     * again: the only `updateAppWidget` calls besides blanking sit behind the shown-content comparison.
     */
    @Test
    fun widgetRefreshBinderCallsStayOffMainAndSkipUnchangedContent() {
        val source = widgetSource("ConversationWidgets.kt")
        val refresh = source.functionBody("refresh")
        // The hop is the expression body, so it sits between the parameter list and the extracted block.
        val hop = Regex("""suspend fun refresh\([^{]*?\)\s*=\s*withContext\(Dispatchers\.IO\) \{""")
        assertTrue("refresh must hop to IO", hop.containsMatchIn(source))
        assertFalse("refresh must not run on Main", "Dispatchers.Main" in refresh)
        val draw = source.functionBody("draw")
        val skip = draw.indexOf("shown[id] == drawn")
        assertTrue("draw must skip identical content", skip in 0 until draw.indexOf("updateAppWidget"))
    }

    /** Composition reads of contact details and alert choices use the committed snapshot, never the writer's lock. */
    @Test
    fun compositionPreferenceReadsNeverTakeTheCommitLock() {
        val pictures = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ContactPictureStore.kt")
        val overrides =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/notifications/ProfileNotificationOverridePreferences.kt",
            )
        val details = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/CommittedContactDetails.kt")
        val pictureReaders = listOf("reference", "current", "hasChoice", "read")
        assertEquals(emptyList<String>(), readersTouchingWriterState(pictures, pictureReaders))
        val detailReaders = listOf("get", "contains", "nickname", "notes")
        assertEquals(emptyList<String>(), readersTouchingWriterState(details, detailReaders))
        val snapshotRead =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/CommittedPreferenceSnapshot.kt")
                .functionSection("read")
        assertTrue(
            "a snapshot read may take the lock only when another preferences instance holds the slot",
            "slot?.takeIf { it.first === preferences }?.second ?: synchronized(lock)" in snapshotRead,
        )
        assertEquals(emptyList<String>(), readersTouchingWriterState(overrides, listOf("get", "hasChoice")))
        val appDetails = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppContactDetails.kt")
        val bypassesSnapshot = { source: String ->
            listOf("contactNotes", "contactNicknameFor", "contactNicknameWithoutRevision").filter { name ->
                val section = source.functionSection(name)
                // A composition reader must never read the live preferences or take the commit lock.
                listOf("readNickname(", "readNotes(", "synchronized(").any(section::contains)
            }
        }
        assertEquals(emptyList<String>(), bypassesSnapshot(appDetails))
        mapOf(
            "contactNotes" to ("records.notes(" to "ContactNotesPreferences.readNotes(host.preferences, "),
            "contactNicknameWithoutRevision" to ("records.nickname(" to "synchronized(lock) { records }.nickname("),
        ).forEach { (reader, change) ->
            val probe = appDetails.replace(change.first, change.second)
            assertEquals("a bypass in $reader must be caught", listOf(reader), bypassesSnapshot(probe))
        }
        val recordRead = "records[CONTACT_PICTURE_PREFIX"
        mapOf(
            "a locked read must be caught" to "synchronized(lock) { records }[CONTACT_PICTURE_PREFIX",
            "a live preference read must be caught" to "preferences.all[CONTACT_PICTURE_PREFIX",
        ).forEach { (message, bypass) ->
            val probe = pictures.replace(recordRead, bypass)
            assertEquals(message, listOf("current"), readersTouchingWriterState(probe, pictureReaders))
        }
    }

    /** Library tiles decode the sender's thumbhash through the shared helper, which decodes on Default, not Main. */
    @Test
    fun libraryTilesDecodeThumbhashesOffMain() {
        val tile =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/GlobalAttachmentCards.kt")
                .functionBody("GlobalAttachmentTile")
        assertTrue("library tiles must use the off-main thumbhash helper", "rememberThumbhashImage(" in tile)
        assertFalse("library tiles must not decode in composition", "Thumbhash.decodeToBitmap" in tile)
        val helperPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaImageFirstFrameHelpers.kt"
        val helper = appModuleSource(helperPath).functionBody("rememberThumbhashImage")
        val offMain = helper.indexOf("withContext(Dispatchers.Default)")
        assertTrue("the shared helper must switch to Default", offMain >= 0)
        assertTrue(
            "the decode must run inside that switch",
            helper.indexOf("Thumbhash.decodeToImageBitmapCached") > offMain,
        )
    }

    /** The retained-upload budget walks every conversation's upload queue, so debug builds trip when it leaves Main. */
    @Test
    fun retainedUploadBudgetAssertsMainBeforeTouchingAnyQueue() {
        val budget = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/RetainedUploadBudget.kt")
        assertGuardPrecedesMutation(budget.functionSection("enforce"), "RetainedUploadBudget.enforce", "owners()")
        assertTrue(
            "the guard follows the limits' switch",
            "assertMainThread(limits.checksMainThread)" in budget.functionSection("enforce"),
        )
        val factory =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/RetainedUploadSpill.kt")
                .substringAfter("fun WhiteNoiseAppState.newRetainedConversationStates(")
                .substringBefore("\n/**")
        assertTrue("the app's budget checks in debug builds", "checksMainThread = BuildConfig.DEBUG" in factory)
    }

    /** Reader functions in [source] that take a lock or read the preferences instead of the committed snapshot. */
    private fun readersTouchingWriterState(
        source: String,
        readers: List<String>,
    ): List<String> =
        readers.filter { name ->
            val section = source.functionSection(name)
            "synchronized(" in section || "preferences." in section
        }

    /** Functions that touch the encrypted widget map outside the IO gate and without a worker-thread contract. */
    private fun widgetStoreAccessesOnCallerThread(source: String): List<String> {
        listOf("read", "save", "remove", "removeAccounts").forEach { source.functionSection(it) }
        val declarations = Regex("""\bfun\s+(?:<[^>]+>\s*)?(\w+)\s*\(""").findAll(source).toList()
        return declarations
            .filterIndexed { index, declaration ->
                val end = declarations.getOrNull(index + 1)?.range?.first ?: source.length
                val section = source.substring(declaration.range.first, end)
                val annotations = source.substring(0, declaration.range.first).replace(MODIFIERS_AT_END, "")
                "store." in section && "offMain {" !in section && !annotations.endsWith("@WorkerThread")
            }.map { it.groupValues[1] }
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

    @Test
    fun plainTextReaderPreparesEmojiAndSentencesOffMain() {
        val source =
            listOf(
                File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/ReaderTextSelection.kt"),
                File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/ReaderTextSelection.kt"),
            ).first(File::exists).readText()
        val body = source.substringAfter("fun ReaderSelectablePlainText(").substringBefore("fun reportIfReady")
        val prepare =
            source.substringAfter("fun rememberPreparedPlainText(").substringBefore("fun ReaderSelectablePlainText")
        assertTrue("withContext(dispatcher)" in prepare)
        assertTrue("Dispatchers.Default" in source.substringBefore("fun rememberPreparedPlainText("))
        assertTrue("it.text == text" in prepare)
        assertTrue("EmojiShortcodes.annotate" in prepare)
        assertTrue("choices" in prepare)
        assertFalse("remember(text) { EmojiShortcodes.annotate" in body)
        assertFalse("ttsSentenceAccessibilityActions(leafId" in body)
    }

    /** A long plain text is annotated and cut into all of its slices off Main, and only for its own text (#6475). */
    @Test
    fun longPlainTextReaderPreparesItsSlicesOffMain() {
        val source = mainSourceFile("ui/conversation/messages/ReaderPlainTextDocument.kt").readText()
        val prepare = source.functionSection("rememberReaderSlices")
        val worker = prepare.substringAfter("withContext(dispatcher) {\n", "").substringBefore("\n            }\n")
        assertTrue("EmojiShortcodes.annotate" in worker)
        assertTrue("readerTextSlices(text).toList()" in worker)
        assertTrue("the block ends before the opening slices", "val opening" !in worker)
        val dispatcher =
            mainSourceFile("ui/conversation/messages/ReaderTextSelection.kt")
                .readText()
                .substringAfter("val LocalReaderPreparationDispatcher =", "")
                .substringBefore("\n\n")
        assertTrue("Dispatchers.Default" in dispatcher)
        assertTrue("it.text == text" in prepare)
        assertFalse("EmojiShortcodes.annotate" in source.functionSection("ReaderPlainTextDocument"))
    }

    /** Account-wide Smart Folder pending-send FFI reads stay off Main (#5968). */
    @Test
    fun smartFolderSummaryFfiReadsStayOffMain() {
        val subscriptions = sourceFile("ChatListLiveSubscriptions.kt").readText().functionSection("bind")
        assertTrue(
            "folderPendingSends binding must run through marmotIo",
            "appState.marmotIo(MarmotTraceSection.CHAT_LIST_READ) { folderPendingSends(account) }" in subscriptions,
        )
        val summary = sourceFile("SmartFolderSummary.kt").readText()
        assertTrue(
            "SmartFolderSummary must default ioDispatcher to Dispatchers.IO",
            "ioDispatcher: CoroutineDispatcher = Dispatchers.IO" in summary,
        )
        val readBody = summary.functionSection("readFactsOffMain")
        assertTrue("readFactsOffMain must dispatch to ioDispatcher", "withContext(ioDispatcher)" in readBody)
    }

    /**
     * Folder counts over loaded rows run on Default, and no Settings or chip source evaluates one itself (#6474). Only
     * an account's first page may be counted by the caller, which is bounded.
     */
    @Test
    fun loadedFolderCountsAreEvaluatedOffMain() {
        val store = sourceFile("LoadedFolderCounts.kt").readText()
        assertTrue("counts must default to Default", "dispatcher: CoroutineDispatcher = Dispatchers.Default" in store)
        val update = store.functionSection("update")
        val offMain = update.indexOf("withContext(dispatcher)")
        val evaluated = update.indexOf("input.count(")
        val current = update.indexOf("currentRequest()")
        val publication = update.indexOf("published =")
        assertTrue("a round must leave the caller's thread", offMain >= 0)
        assertTrue("folders must be evaluated inside that switch", evaluated > offMain)
        assertTrue(
            "publication must recheck the caller's current request after counting",
            current > evaluated && publication > current,
        )
        val firstPage = store.functionSection("firstPageCount")
        val bound = firstPage.indexOf("input.rows.firstPage(FIRST_PAGE_ROWS)")
        assertTrue("the caller's thread may only count a bounded page", bound >= 0)
        assertTrue("the bound comes before the count", firstPage.indexOf(".count(displayTitle)") > bound)
        assertTrue("a page is two windows of 50 rows", "FIRST_PAGE_ROWS = 100" in store)
        val readers =
            listOf(
                "ui/settings/ChatFolderCounts.kt",
                "ui/chats/ChatFolderChipModel.kt",
                "ui/chats/ChatFolderCountReader.kt",
            )
        assertEquals(emptyList<String>(), readers.filter { evaluatesFolderRows(mainSource(it)) })
        val chips = mainSource("ui/chats/ChatFolderChipModel.kt")
        val bypass = chips.replace("countOf = counts::count", "countOf = { folderContext.resolveChatIds(it) }")
        assertTrue("a resolver call in composition must be caught", evaluatesFolderRows(bypass))
    }

    /** Whether [source] matches or counts a folder's rows itself instead of reading the evaluated counts. */
    private fun evaluatesFolderRows(source: String): Boolean =
        listOf(
            "chatFolderChatIds(",
            "resolveChatIds",
            "smartFolderMatches(",
            "heldRowCountIsLowerBound(",
            "memberBasedFolderPending(",
            "engineMuted(",
            "input.count(",
        ).any(source::contains)

    private fun appStateSource(): File = sourceFile("AppState.kt")

    private fun widgetSource(name: String) = mainSource("widget/$name")

    private fun profilePresentationsSource(): File = sourceFile("AppProfilePresentations.kt")

    /** Reads every source file that contributes attachment-cache behavior to conversation controllers. */
    private fun controllerSources(): String =
        listOf(
            chatsControllerSource(),
            conversationControllerSource(),
            sourceFile("AttachmentControllerCache.kt").readText(),
            sourceFile("ConversationAttachmentPresentation.kt").readText(),
            sourceFile("ConversationUploadedMediaCache.kt").readText(),
        ).joinToString(separator = "\n")

    private fun sourceFile(name: String): File = mainSourceFile("state/$name")

    private companion object {
        /** Visibility and suspend modifiers between a function's annotations and its `fun` keyword. */
        val MODIFIERS_AT_END =
            Regex("""(?:\s*\b(?:private|internal|public|protected|suspend|inline|override)\b)*\s*$""")
    }
}
