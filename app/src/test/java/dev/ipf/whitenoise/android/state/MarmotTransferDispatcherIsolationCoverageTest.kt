package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.ACCOUNT
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.IO_THREAD_NAME
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.SELF_HEX
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.SOURCE_GROUP
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.SOURCE_MSG
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.TARGET_GROUP
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.TINY_PNG
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.TRANSFER_THREAD_NAME
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.fixtureEmojiSet
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.groupNotificationUpdate
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.marmotProxy
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.mediaReference
import dev.ipf.whitenoise.android.state.MarmotTransferTestFixtures.unusedPushWakeHost
import dev.ipf.whitenoise.android.ui.group.uploadGroupAvatarIfCurrent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Invariant gate for #5387: long-running media uploads, Blossom downloads, sticker/emoji-set network transfers,
 * custom-emoji artwork uploads, and `catchUpAccounts()` run on the dedicated bounded [MarmotDispatchers.marmotTransfer]
 * lane and never on [MarmotDispatchers.marmotIo], while short local DB, projection, and commit-locked admission calls
 * stay on [MarmotDispatchers.marmotIo] so saturated transfers cannot head-of-line block UI or same-chat commits.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class MarmotTransferDispatcherIsolationCoverageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val createdStates = mutableListOf<WhiteNoiseAppState>()

    /** Binds Main to Robolectric's Looper and resets shared group avatar state before each test. */
    @Before
    fun setUp() {
        Dispatchers.setMain(Handler(Looper.getMainLooper()).asCoroutineDispatcher("MarmotTransferIsolation"))
        GroupAvatarImageLoader.clear()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Joins each state's scopes while the looper still runs, then restores Main and clears avatar caches. */
    @After
    fun tearDown() {
        GroupAvatarImageLoader.clear()
        runBlocking { completeWithMainLooper { joinScopesAndResetMain(*createdStates.toTypedArray()) } }
    }

    /**
     * End-to-end concurrency proof: saturating every slot of `MarmotDispatchers.marmotTransfer` never head-of-line
     * blocks short `marmotIo` reads/writes or commit-locked text forward admissions on `WhiteNoiseAppState`.
     */
    @Test
    fun saturatedTransferLaneNeverHeadOfLineBlocksShortMarmotIoOrCommitLockedTextForwards() =
        runBlocking {
            val slots = MarmotDispatchers.MARMOT_TRANSFER_PARALLELISM
            val releaseStall = CountDownLatch(1)
            val allTransferSlotsOccupied = CountDownLatch(slots)
            val runningTransfers = AtomicInteger(0)
            val state =
                testAppState(
                    runtime =
                        AppMarmotRuntime(
                            "test-isolation",
                            marmotProxy(
                                onTransferCall = {
                                    runningTransfers.incrementAndGet()
                                    allTransferSlotsOccupied.countDown()
                                    releaseStall.await(10, TimeUnit.SECONDS)
                                },
                            ),
                        ),
                    marmotIoDispatcher = MarmotDispatchers.marmotIo,
                    marmotTransferDispatcher = MarmotDispatchers.marmotTransfer,
                )
            val stalledTransfers =
                List(slots + 4) { index ->
                    async(Dispatchers.Default) { runTransferSample(state, index) }
                }
            var queuedTransfer: Job? = null
            try {
                // Wait until all slots are occupied BEFORE launching the queued probe so it cannot race ahead.
                assertTrue(
                    "all $slots marmotTransfer slots must saturate",
                    allTransferSlotsOccupied.await(5, TimeUnit.SECONDS),
                )
                assertEquals("marmotTransfer must enforce its bounded cap", slots, runningTransfers.get())
                val queuedTransferStarted = CompletableDeferred<Unit>()
                queuedTransfer =
                    launch(Dispatchers.Default) {
                        state.marmotTransfer {
                            queuedTransferStarted.complete(Unit)
                            catchUpAccounts()
                        }
                    }
                assertNull(
                    "full marmotTransfer lane must queue extra work",
                    withTimeoutOrNull(200) { queuedTransferStarted.await() },
                )
                assertShortMarmotIoCallsCompleteImmediately(state)
                assertCommitLockedTextForwardCompletesUnderSaturation(state)
            } finally {
                releaseStall.countDown()
                withTimeout(5_000) {
                    stalledTransfers.forEach { it.await() }
                    queuedTransfer?.join()
                }
            }
        }

    /**
     * End-to-end production routing proof across forward, catch-up, Blossom group avatar, public avatar upload,
     * sticker library, and emoji-set paths on distinct named IO and transfer threads.
     */
    @Test
    fun productionTransferPathsRunOnTransferLaneWhileShortCallsStayOnMarmotIo() =
        runBlocking {
            val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD_NAME) }
            val transferExecutor = Executors.newSingleThreadExecutor { Thread(it, TRANSFER_THREAD_NAME) }
            val threadByMethod = ConcurrentHashMap<String, MutableList<String>>()
            val state =
                testAppState(
                    runtime =
                        AppMarmotRuntime(
                            "test-routing",
                            marmotProxy(
                                onCall = { methodName ->
                                    threadByMethod
                                        .computeIfAbsent(methodName) { mutableListOf() }
                                        .add(Thread.currentThread().name)
                                },
                            ),
                        ),
                    marmotIoDispatcher = ioExecutor.asCoroutineDispatcher(),
                    marmotTransferDispatcher = transferExecutor.asCoroutineDispatcher(),
                )
            try {
                completeWithMainLooper { exerciseProductionForwardFlow(state) }
                completeWithMainLooper { state.pushWakeRecovery.catchUpAccounts() }
                completeWithMainLooper {
                    val loader = requireNotNull(state.encryptedGroupIdentityLoader(groupNotificationUpdate()))
                    assertNotNull(loader())
                }
                completeWithMainLooper { exerciseProductionGroupAvatarAndPacks(state) }
                assertShortMarmotIoCallsCompleteImmediately(state)
                assertMethodsRanOnThread(threadByMethod, TRANSFER_METHODS, TRANSFER_THREAD_NAME)
                assertMethodsRanOnThread(threadByMethod, SHORT_IO_METHODS, IO_THREAD_NAME)
            } finally {
                ioExecutor.shutdownNow()
                transferExecutor.shutdownNow()
            }
        }

    /** Proves queued catch-up and group-avatar uploads skip native execution if ownership goes stale while queued. */
    @Test
    fun queuedTransferWorkSkipsNativeCallWhenOwnerGoesStale() =
        runBlocking {
            val nativeCalls = AtomicInteger(0)
            val stall = CountDownLatch(1)
            val occupied = CountDownLatch(1)
            val queuedDispatches = CountDownLatch(2)
            val transferExecutor = Executors.newSingleThreadExecutor { Thread(it, TRANSFER_THREAD_NAME) }
            val transferDelegate = transferExecutor.asCoroutineDispatcher()
            val countingTransferDispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        val queuedWhileOccupied = occupied.count == 0L
                        transferDelegate.dispatch(context, block)
                        if (queuedWhileOccupied) queuedDispatches.countDown()
                    }
                }
            val state =
                testAppState(
                    runtime = AppMarmotRuntime("test-stale", marmotProxy(onCall = { nativeCalls.incrementAndGet() })),
                    marmotIoDispatcher = MarmotDispatchers.marmotIo,
                    marmotTransferDispatcher = countingTransferDispatcher,
                )
            val blocker =
                launch(Dispatchers.Default) {
                    state.marmotTransfer {
                        occupied.countDown()
                        stall.await(5, TimeUnit.SECONDS)
                    }
                }
            try {
                assertTrue(occupied.await(5, TimeUnit.SECONDS))
                val stillCurrent = AtomicBoolean(true)
                val draft = ImageUploadDraft(TINY_PNG, "image/png", null, "1x1", null)
                val queuedUpload =
                    async(Dispatchers.Default) {
                        state.uploadGroupAvatarIfCurrent(ACCOUNT, draft, stillCurrent::get)
                    }
                val queuedCatchUp =
                    async(Dispatchers.Default) {
                        object : PushWakeRecoveryHost by unusedPushWakeHost(state) {
                            override suspend fun <T> marmotTransfer(
                                traceSection: String,
                                block: suspend MarmotInterface.() -> T,
                            ): T = state.marmotTransfer(traceSection, block)
                        }.runBestEffortCatchUp(stillCurrent::get)
                    }
                assertTrue(
                    "both callers must queue on the occupied transfer lane before ownership goes stale",
                    queuedDispatches.await(5, TimeUnit.SECONDS),
                )
                stillCurrent.set(false)
                stall.countDown()
                assertNull(withTimeout(5_000) { queuedUpload.await() })
                assertEquals(
                    AccountCatchUpAttemptOutcome.SkippedBeforeNative,
                    withTimeout(5_000) { queuedCatchUp.await() },
                )
                assertEquals("stale queued transfers must not invoke native FFI", 0, nativeCalls.get())
            } finally {
                stall.countDown()
                withTimeout(5_000) { blocker.join() }
                transferExecutor.shutdownNow()
            }
        }

    /**
     * Structural invariant across every main Kotlin source file: no `marmotIo` block (or `marmotIo`-wrapping helper)
     * may invoke transfer/Blossom/pack/catch-up FFI calls, branch directions stay intact, and short calls remain on
     * `marmotIo`.
     */
    @Test
    fun noMainSourceDispatchesTransferOrCatchUpCallsOnMarmotIo() {
        val violations =
            appMainKotlinFiles().flatMap { file ->
                MarmotTransferIsolationScanner.findForbiddenCalls(file.name, file.readText())
            }
        assertTrue(
            "Long-running transfer/catch-up FFI calls must dispatch on marmotTransfer, never marmotIo: $violations",
            violations.isEmpty(),
        )
        assertTrue(
            "commitGroupImageBytes must send non-null drafts to marmotTransfer and null clears to marmotIo",
            MarmotTransferIsolationScanner.hasValidGroupImageBranchDirection(
                mainSource("state/ConversationControllerGroupProfile.kt"),
            ),
        )
        EXPECTED_TRANSFER_OWNERS.forEach { (relativePath, markers) ->
            val source = mainSource(relativePath)
            markers.forEach { marker ->
                assertTrue("$relativePath must retain transfer dispatch marker: $marker", marker in source)
            }
        }
        assertShortCallsRemainOnMarmotIo()
    }

    /** A single-group fetch must never occupy the short local lane, even through an optional-runtime helper. */
    @Test
    fun scannerRoutesGroupCatchUpToTransfersOnly() {
        val fetch = "{ if (current()) catchUpGroup(accountRef, groupIdHex, null) else null }"
        val helper = "fun scoped(block: Action) = appState.marmotIoIfAvailable { block() }"
        for (lane in listOf("marmotIo", "marmotIoIfAvailable", "scoped")) {
            for (argument in listOf(" $fetch", "($fetch)", "(block = $fetch)")) {
                val source = "$helper\nfun change() = $lane$argument"
                assertEquals(
                    source,
                    listOf("Gap.kt:2 calls catchUpGroup inside $lane"),
                    MarmotTransferIsolationScanner.findForbiddenCalls("Gap.kt", source),
                )
            }
        }
        val traced = "marmotIo(MarmotTraceSection.CATCH_UP, $fetch)"
        assertTrue(MarmotTransferIsolationScanner.findForbiddenCalls("Gap.kt", traced).isNotEmpty())
        for (argument in listOf(" $fetch", "($fetch)", "(block = $fetch)")) {
            val allowed = "marmotIoIfAvailable { marmotTransfer$argument }"
            assertTrue(MarmotTransferIsolationScanner.findForbiddenCalls("Gap.kt", allowed).isEmpty())
        }
    }

    /** Negative self-tests proving the scanner catches direct, qualified, indirected, and reversed regressions. */
    @Test
    fun scannerCatchesDirectQualifiedIndirectedAndReversedViolations() {
        for (method in listOf("catchUpAccounts", "catchUpAccountsWithId")) {
            val bad = "marmotIo { $method() }"
            val hits = MarmotTransferIsolationScanner.findForbiddenCalls("Wake.kt", bad)
            assertEquals(listOf("Wake.kt:1 calls $method inside marmotIo"), hits)
        }
        val directBad = "suspend fun f() = appState.marmotIo { downloadMedia(a, g, m, r) }"
        val qualifiedBad = "suspend fun f() = marmotIo { takeIf { ok() }?.downloadGroupBlossomImage(a, g) }"
        val indirectedBad =
            """
            suspend fun <T> scoped(block: suspend MarmotInterface.() -> T): T = marmotIo { block() }
            suspend fun load() = scoped { fetchEmojiSetAsset(a, c, e, s) }
            """.trimIndent()
        val reversedGroupBranch =
            """
            val run = if (draft != null) { { appState.marmotIo(it) } } else { { appState.marmotTransfer(it) } }
            if (draft != null) { updateGroupImage(a, g, b, m) } else { clearGroupImage(a, g) }
            """.trimIndent()
        assertTrue(MarmotTransferIsolationScanner.findForbiddenCalls("Direct.kt", directBad).isNotEmpty())
        assertTrue(MarmotTransferIsolationScanner.findForbiddenCalls("Qualified.kt", qualifiedBad).isNotEmpty())
        assertTrue(MarmotTransferIsolationScanner.findForbiddenCalls("Indirect.kt", indirectedBad).isNotEmpty())
        assertFalse(MarmotTransferIsolationScanner.hasValidGroupImageBranchDirection(reversedGroupBranch))
    }

    /** Dispatches one sample transfer operation on `marmotTransfer` for saturation tests. */
    private suspend fun runTransferSample(
        state: WhiteNoiseAppState,
        index: Int,
    ) {
        when (index % 3) {
            0 -> state.marmotTransfer(MarmotTraceSection.CATCH_UP) { catchUpAccounts() }
            1 ->
                state.marmotTransfer {
                    downloadMedia(ACCOUNT, SOURCE_GROUP, SOURCE_MSG, mediaReference("f-$index.txt", "a"))
                }
            else -> state.marmotTransfer { downloadGroupBlossomImage(ACCOUNT, TARGET_GROUP) }
        }
    }

    /** Runs the four latency-critical short FFI operations on `marmotIo` under a tight timeout. */
    private suspend fun assertShortMarmotIoCallsCompleteImmediately(state: WhiteNoiseAppState) {
        withTimeout(2_000) {
            val query = TimelineMessageQueryFfi.page(TARGET_GROUP, null, null, null, null, null, 20u)
            val page = state.marmotIo { timelineMessages(ACCOUNT, query) }
            val parsed = state.marmotIo { parseMarkdown("**hello**") }
            val accepted = state.marmotIo { sendTextWithClientToken(ACCOUNT, TARGET_GROUP, "hi", "tok-1") }
            val readRow = state.marmotIo { markTimelineMessageRead(ACCOUNT, TARGET_GROUP, "m1") }
            assertEquals(emptyList<Any>(), page.messages)
            assertFalse(parsed.truncated)
            assertEquals("tok-1", accepted.clientToken)
            assertNull(readRow)
        }
    }

    /** Proves a commit-locked text forward completes promptly even when every `marmotTransfer` slot is saturated. */
    private suspend fun assertCommitLockedTextForwardCompletesUnderSaturation(state: WhiteNoiseAppState) {
        withTimeout(2_000) {
            completeWithMainLooper {
                state
                    .forwardTransport(sourceAccount = ACCOUNT, account = ACCOUNT)
                    .publishBatch(
                        targetGroupIdHex = TARGET_GROUP,
                        messages = listOf(PreparedForwardMessage.Text("hello under saturation")),
                        uploadedReferences = emptyMap(),
                        startIndex = 0,
                        clientTokenFor = { "sat-text-tok-$it" },
                        onBeforeMessagePublished = {},
                        onMessagePublished = {},
                    )
            }
        }
    }

    /** Exercises real `forwardTransport` materialize, upload, and `publishBatch` calls. */
    private suspend fun exerciseProductionForwardFlow(state: WhiteNoiseAppState) {
        val transport = state.forwardTransport(sourceAccount = ACCOUNT, account = ACCOUNT)
        val attachment =
            transport.materialize(
                sourceGroupIdHex = SOURCE_GROUP,
                sourceMessageIdHex = SOURCE_MSG,
                source = ForwardAttachmentSource(attachmentIndex = 0, reference = mediaReference("note.txt", "a")),
            )
        val mediaMessage =
            PreparedForwardMessage.Media(caption = null, attachments = listOf(attachment), expiresAtSeconds = null)
        val uploadedRefs = transport.upload(targetGroupIdHex = TARGET_GROUP, message = mediaMessage)
        transport.publishBatch(
            targetGroupIdHex = TARGET_GROUP,
            messages = listOf(mediaMessage),
            uploadedReferences = mapOf(0 to uploadedRefs),
            startIndex = 0,
            clientTokenFor = { "forward-tok-$it" },
            onBeforeMessagePublished = {},
            onMessagePublished = {},
        )
    }

    /** Exercises real public avatar upload, emoji-set backend, and sticker library routing. */
    private suspend fun exerciseProductionGroupAvatarAndPacks(state: WhiteNoiseAppState) {
        val draft = ImageUploadDraft(TINY_PNG, "image/png", null, "1x1", null)
        assertNotNull(state.uploadGroupAvatarIfCurrent(ACCOUNT, draft) { true })
        val emojiBackend = state.emojiSetsBackend(ACCOUNT, state.runtimeGeneration, ACCOUNT)
        val set = fixtureEmojiSet()
        emojiBackend.sets(null)
        emojiBackend.discover(null)
        emojiBackend.userList()
        emojiBackend.fetch("coord")
        emojiBackend.current(set.coordinate)
        emojiBackend.cover(set)
        emojiBackend.emojiImage(set, "wave")
        emojiBackend.installedEmojiImage(set, "wave")
        val stickers = AccountStickers(ACCOUNT, state, StickerImages(1024L * 1024L) { 1 })
        try {
            stickers.library.reloadInstalled()
            stickers.library.sync(force = true)
            val pack = stickers.library.lookUp("pack")
            stickers.library.install(pack)
            stickers.library.uninstall(pack)
            stickers.library.shareLink(pack)
        } finally {
            stickers.close()
        }
    }

    /** Asserts every method in [methods] ran at least once and exclusively on [expectedThread]. */
    private fun assertMethodsRanOnThread(
        threadByMethod: Map<String, List<String>>,
        methods: List<String>,
        expectedThread: String,
    ) {
        methods.forEach { method ->
            val threads = threadByMethod[method].orEmpty()
            assertTrue("expected $method to be invoked on production path", threads.isNotEmpty())
            assertTrue(
                "$method must run on $expectedThread, ran on $threads",
                threads.all { it.substringBefore(" @") == expectedThread },
            )
        }
    }

    /** Positive control ensuring latency-critical short local/control-plane FFI calls stay on `marmotIo`. */
    private fun assertShortCallsRemainOnMarmotIo() {
        assertTrue("marmotIo { parseMarkdown(text) }" in mainSource("state/TimelineMarkdownHydration.kt"))
        val submitVisibleRead =
            mainSource("state/ConversationControllerReadState.kt").functionBody("submitVisibleReadUpTo")
        val marmotIoStart = submitVisibleRead.indexOf("appState.marmotIo {")
        assertTrue(marmotIoStart >= 0)
        val marmotIoBlock =
            submitVisibleRead.kotlinBlockFrom(
                submitVisibleRead.indexOf('{', marmotIoStart),
                "submitVisibleReadUpTo marmotIo",
            )
        assertTrue("markTimelineMessageRead(" in marmotIoBlock && "marmotTransfer" !in submitVisibleRead)
        assertTrue("marmotIo(MarmotTraceSection.TEXT_SEND)" in mainSource("state/DurableLocalSends.kt"))
        assertTrue("marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(" in mainSource("state/AppState.kt"))
        assertTrue(".async { marmotIo(block) }" in mainSource("state/AppStateForwardTransport.kt"))
        assertTrue(
            "appState.marmotIo(MarmotTraceSection.MEDIA_UPLOAD) {" in mainSource("state/ConversationControllerSend.kt"),
        )
    }

    /** Builds a `WhiteNoiseAppState` wired to [runtime] with explicit `marmotIo` and `marmotTransfer` lanes. */
    private fun testAppState(
        runtime: AppMarmotRuntime,
        marmotIoDispatcher: CoroutineDispatcher,
        marmotTransferDispatcher: CoroutineDispatcher,
    ): WhiteNoiseAppState {
        val prefs = context.getSharedPreferences("wn-5387-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { SELF_HEX },
            accounts = listOf(stateBAccount(ACCOUNT, SELF_HEX)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = runtime,
            marmotIoDispatcher = marmotIoDispatcher,
            marmotTransferDispatcher = marmotTransferDispatcher,
            preferences = prefs,
        ).also { createdStates += it }
    }

    /** Runs [block] off `runBlocking`'s children and idles Robolectric's Main looper until it finishes. */
    private suspend fun completeWithMainLooper(block: suspend () -> Unit) {
        val work = CoroutineScope(Job()).async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            awaitConversationCondition { work.isCompleted }
        } finally {
            work.cancel()
        }
        work.await()
    }

    private companion object {
        val TRANSFER_METHODS =
            listOf(
                "downloadMedia",
                "uploadMedia",
                "catchUpAccountsWithId",
                "downloadGroupBlossomImage",
                "uploadProfileImage",
                "syncEmojiSets",
                "userEmojiList",
                "fetchEmojiSet",
                "fetchEmojiSetCover",
                "fetchEmojiSetAsset",
                "syncStickerPacks",
                "fetchStickerPack",
                "installStickerPack",
                "uninstallStickerPack",
            )
        val SHORT_IO_METHODS =
            listOf(
                "timelineMessages",
                "parseMarkdown",
                "sendTextWithClientToken",
                "markTimelineMessageRead",
                "chatListRow",
                "groupDetails",
                "localSendStatus",
                "sendPreparedMediaWithClientToken",
                "emojiSets",
                "emojiSet",
                "readInstalledCustomEmoji",
                "stickerPacks",
                "stickerPackShareLink",
            )

        /** Production files expected to dispatch their transfer or catch-up operations on `marmotTransfer`. */
        val EXPECTED_TRANSFER_OWNERS =
            mapOf(
                "state/ConversationControllerSend.kt" to
                    listOf(
                        "marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD)",
                        "uploadComposerMediaFilesWithToken(",
                        "uploadComposerDraftFiles(",
                        "uploadOwnedDraftCopyFiles(",
                    ),
                "state/ConversationControllerMedia.kt" to
                    listOf("marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD)", "uploadComposerMediaWithToken("),
                "state/AppStateForwardTransport.kt" to
                    listOf(
                        "marmotTransfer { uploadMediaFiles(",
                        "marmotTransfer {",
                        "downloadMedia(request.accountRef, request.groupIdHex, request.messageIdHex, reference)",
                    ),
                "state/AppStatePushWakeRecovery.kt" to
                    listOf("marmotTransfer(MarmotTraceSection.CATCH_UP)", "catchUpAccountsWithId()"),
                "state/GroupChangePrompt.kt" to listOf("marmotTransfer {", "catchUpGroup("),
                "state/GroupLocalRemoval.kt" to listOf("marmotTransfer { catchUpAccounts() }"),
                "state/AppReviewDemoNative.kt" to
                    listOf("appState.marmotTransfer(MarmotTraceSection.CATCH_UP) { catchUpAccounts() }"),
                "state/GroupPictureDownload.kt" to
                    listOf("marmotTransfer {", "if (mayStart()) downloadGroupBlossomImage("),
                "state/ViewerGroupImageCommit.kt" to
                    listOf("appState.marmotTransfer { downloadGroupBlossomImage("),
                "state/AppProfileSignUp.kt" to listOf("appState.marmotTransfer { uploadProfileImage("),
                "ui/profile/ProfileEditScreen.kt" to listOf("appState.marmotTransfer {"),
                "ui/group/GroupAvatarUploadAttempt.kt" to listOf("marmotTransfer {", "uploadProfileImage("),
                "state/ConversationControllerGroupProfile.kt" to listOf("appState.marmotTransfer(it)"),
                "state/TaggedComposerDraftAdmission.kt" to
                    listOf("appState.marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD)", "uploadEmojiArtwork("),
                "state/ConversationReactionTransport.kt" to
                    listOf("appState.marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD)", "uploadEmojiArtwork("),
                "state/StickerConversationActions.kt" to
                    listOf(
                        "appState.marmotTransfer { syncStickerPacks(",
                        "appState.marmotTransfer { fetchStickerPack(",
                        "appState.marmotTransfer { installStickerPack(",
                        "appState.marmotTransfer { uninstallStickerPack(",
                        "appState.marmotTransfer { fetchStickerAsset(",
                    ),
                "state/EmojiSetsController.kt" to listOf("marmotTransfer {"),
            )
    }
}
