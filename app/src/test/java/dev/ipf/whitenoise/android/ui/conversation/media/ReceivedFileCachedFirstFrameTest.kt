package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.state.AttachmentTransferCoordinator
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.hasCachedAttachmentInMemory
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.NoDrafts
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.runningLocalAccount
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceivedFileCachedFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var cacheDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var coordinator: AttachmentTransferCoordinator
    private val productionCacheDirs = mutableListOf<File>()
    private val keyProvider =
        DiskByteCacheKeyProvider {
            SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        }

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("received-file-first-frame").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        coordinator = AttachmentTransferCoordinator(scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        cacheDir.deleteRecursively()
        productionCacheDirs.forEach(File::deleteRecursively)
    }

    @Test
    fun coldEncryptedL2HitIsAvailableOnFirstCapturedFrameForEitherDownloadPolicy() {
        val writer = DiskByteCache(cacheDir, maxBytes = 1024, keyProvider = keyProvider)
        val keys = listOf("documents-off", "documents-on")
        keys.forEachIndexed { index, key -> writer.put(key, ByteArray(40) { (index + 3).toByte() }) }
        val cold = DiskByteCache(cacheDir, maxBytes = 1024, keyProvider = keyProvider)
        val remoteCalls = AtomicInteger(0)
        val firstFrames = mutableMapOf<String, MutableList<AttachmentTransferState>>()
        val l1 = mutableMapOf<String, ByteArray>()
        val showConversation = mutableStateOf(true)
        composeRule.setContent {
            if (showConversation.value) {
                Column {
                    CachedReceivedFile(
                        key = keys[0],
                        autoDownloadAllowed = false,
                        cold = cold,
                        l1 = l1,
                        firstFrames = firstFrames,
                        remoteCalls = remoteCalls,
                    )
                    CachedReceivedFile(
                        key = keys[1],
                        autoDownloadAllowed = true,
                        cold = cold,
                        l1 = l1,
                        firstFrames = firstFrames,
                        remoteCalls = remoteCalls,
                    )
                }
            }
        }
        awaitVisible(keys)
        composeRule.runOnIdle {
            keys.forEach { key ->
                assertEquals(AttachmentTransferState.Available, firstFrames.getValue(key).first())
                assertFalse("an availability-only L2 probe must not hydrate L1", l1.containsKey(key))
            }
            assertEquals(0, remoteCalls.get())
            showConversation.value = false
        }
        composeRule.runOnIdle { showConversation.value = true }
        awaitVisible(keys)
        composeRule.runOnIdle {
            keys.forEach { key ->
                assertTrue(firstFrames.getValue(key).all { it == AttachmentTransferState.Available })
            }
            assertEquals("reopening must not start remote work", 0, remoteCalls.get())
        }
    }

    /** Holds disk hydration to check that the card exposes metadata before enabling its action. */
    @Test
    fun receivedFilesShowMetadataWhileCheckingAndEnableActionsAfterwards() {
        val cases =
            listOf(
                productionCase("documents-off", autoDownloadAllowed = false),
                productionCase("documents-on", autoDownloadAllowed = true),
                productionCase("uncached-document", autoDownloadAllowed = false, retained = false),
            )
        val pendingBounds =
            try {
                composeRule.setThemed {
                    Column {
                        cases.forEach { case ->
                            MediaFileBubble(
                                messageIdHex = case.messageIdHex,
                                attachmentIndex = 0,
                                reference = case.reference,
                                controller = case.controller,
                                appState = case.appState,
                                senderKey = SENDER_ID,
                                senderDisplayName = "Sender",
                                mine = false,
                                timestampText = "09:41",
                            )
                        }
                    }
                }
                val bounds = cases.associate { it.cardTag to assertPendingFileCard(it) }
                assertNoPendingTransferUi(cases.size)
                bounds
            } finally {
                cases.forEach { it.releaseHydration.countDown() }
            }
        assertResolvedFileCards(cases, pendingBounds)
    }

    /** Reads the visible card while the availability check is still blocked. */
    private fun assertPendingFileCard(case: ProductionCase): Rect {
        assertTrue(
            "cold hydration must start for ${case.fileName}",
            case.hydrationEntered.await(5, TimeUnit.SECONDS),
        )
        assertEquals(AttachmentTransferState.Resolving, case.transferState.value)
        val card =
            composeRule
                .onNodeWithTag(case.cardTag, useUnmergedTree = true)
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.HideFromAccessibility))
                .assertIsNotEnabled()
        composeRule.onNodeWithText(case.fileName).assertIsDisplayed()
        return card.fetchSemanticsNode().boundsInRoot
    }

    /** Pending cards communicate file type and timestamp before exposing transfer controls or status. */
    private fun assertNoPendingTransferUi(expectedCards: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onAllNodesWithText("09:41", useUnmergedTree = true).assertCountEquals(expectedCards)
        composeRule
            .onAllNodesWithText(context.getString(R.string.attachment_type_pdf), useUnmergedTree = true)
            .assertCountEquals(expectedCards)
        listOf(
            R.string.media_preparing_attachment,
            R.string.media_preparing_download,
            R.string.media_downloading,
            R.string.media_tap_to_download,
        ).forEach { label ->
            val text = context.getString(label)
            composeRule.onAllNodesWithText(text, useUnmergedTree = true).assertCountEquals(0)
            composeRule.onAllNodesWithContentDescription(text, useUnmergedTree = true).assertCountEquals(0)
        }
        val cancelLabel = context.getString(R.string.media_cancel_download)
        val cancelAction =
            SemanticsMatcher("offers Cancel download") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == cancelLabel
            }
        composeRule.onAllNodes(cancelAction, useUnmergedTree = true).assertCountEquals(0)
        val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        composeRule.onAllNodes(progress, useUnmergedTree = true).assertCountEquals(0)
    }

    /** The same cards become actionable for Open or Download while preserving bounds and cache-hit behavior. */
    private fun assertResolvedFileCards(
        cases: List<ProductionCase>,
        pendingBounds: Map<String, Rect>,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            cases.all { case ->
                val expected = if (case.retained) AttachmentTransferState.Available else AttachmentTransferState.Remote
                val enabledCard = hasTestTag(case.cardTag) and isEnabled()
                case.transferState.value == expected &&
                    composeRule.onAllNodes(enabledCard).fetchSemanticsNodes().size == 1
            }
        }
        val download = context.getString(R.string.media_tap_to_download)
        val pdf = context.getString(R.string.attachment_type_pdf_description)
        composeRule.onAllNodesWithContentDescription(download, useUnmergedTree = true).assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription(pdf, useUnmergedTree = true).assertCountEquals(2)
        cases.forEach { case ->
            val card = composeRule.onNodeWithTag(case.cardTag, useUnmergedTree = true).assertIsEnabled()
            assertEquals(pendingBounds.getValue(case.cardTag), card.fetchSemanticsNode().boundsInRoot)
            composeRule.onNodeWithText(case.fileName).assertIsDisplayed()
            assertFalse(
                "first-frame availability must not hydrate production L1",
                case.controller.hasCachedAttachmentInMemory(case.messageIdHex, 0),
            )
            if (case.retained) {
                assertEquals("a cached first frame must not cross the MDK boundary", 0, case.marmotCalls.get())
            }
            case.controller.releaseAttachmentTransferState(case.messageIdHex, 0)
        }
    }

    /** Own files keep their identity visible while a definitive local cache probe is still blocked. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ownFileRemainsVisibleDuringLocalPreparation() {
        val case = productionCase("own-preparing", autoDownloadAllowed = false)
        try {
            composeRule.setThemed {
                MediaFileBubble(
                    messageIdHex = case.messageIdHex,
                    attachmentIndex = 0,
                    reference = case.reference,
                    controller = case.controller,
                    appState = case.appState,
                    senderKey = ACCOUNT_ID,
                    senderDisplayName = "Me",
                    mine = true,
                )
            }
            assertTrue(case.hydrationEntered.await(5, TimeUnit.SECONDS))
            assertEquals(AttachmentTransferState.Resolving, case.transferState.value)
            composeRule.onNodeWithText(case.fileName).assertExists()
            composeRule.onNodeWithText("Preparing attachment").assertExists()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/own-file-local-preparation.png")
            composeRule
                .onNodeWithTag(fileAttachmentCardTestTag(case.messageIdHex, 0), useUnmergedTree = true)
                .assert(
                    SemanticsMatcher("own metadata is visible during preparation") { node ->
                        !node.config.contains(SemanticsProperties.HideFromAccessibility)
                    },
                )
        } finally {
            case.releaseHydration.countDown()
        }
        composeRule.waitUntil(5_000) { case.transferState.value == AttachmentTransferState.Available }
        composeRule.onNodeWithText(case.fileName).assertExists()
    }

    @Test
    fun initiallyResolvedCardStillReconcilesItsCacheState() {
        val resolveCalls = AtomicInteger(0)
        val state = mutableStateOf(AttachmentTransferState.Available)
        composeRule.setContent {
            val resolved =
                rememberAttachmentFirstFrameCacheResolution(
                    owner = coordinator,
                    key = "outgoing-file",
                    initiallyResolved = true,
                ) {
                    resolveCalls.incrementAndGet()
                    state.value = AttachmentTransferState.Remote
                }
            if (resolved) Text(state.value.name, Modifier.testTag("outgoing-file"))
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("outgoing-file").fetchSemanticsNodes().size == 1 &&
                state.value == AttachmentTransferState.Remote
        }
        composeRule.runOnIdle { assertEquals(1, resolveCalls.get()) }
    }

    @Test
    fun warmL1HitSkipsColdL2Probe() {
        val diskProbeCalls = AtomicInteger(0)
        val coldCache =
            DiskByteCache(
                File(cacheDir, "warm-l1"),
                maxBytes = 1024,
                keyProvider = keyProvider,
                beforeOrphanTmpSweep = diskProbeCalls::incrementAndGet,
            )
        val appState = appState(coldCache, AtomicInteger(0))
        val messageIdHex = "12" + "00".repeat(31)
        val cacheKey = mediaCacheKey(ACCOUNT_REF, GROUP_ID, messageIdHex, 0)
        val request = AttachmentTransferRequest(ACCOUNT_REF, GROUP_ID, messageIdHex, 0)
        composeRule.runOnIdle {
            assertTrue(appState.cacheMediaPlaintext(cacheKey, ByteArray(40) { 8 }))
            assertTrue(runBlocking { appState.hasCachedAttachmentAfterHydration(request) })
        }
        assertEquals("an L1 hit must not hydrate or probe L2", 0, diskProbeCalls.get())
    }

    @Composable
    private fun CachedReceivedFile(
        key: String,
        autoDownloadAllowed: Boolean,
        cold: DiskByteCache,
        l1: MutableMap<String, ByteArray>,
        firstFrames: MutableMap<String, MutableList<AttachmentTransferState>>,
        remoteCalls: AtomicInteger,
    ) {
        val initiallyAvailable = l1.containsKey(key)
        val stateFlow = remember(key) { coordinator.acquireState(key, initiallyAvailable) }
        DisposableEffect(key) {
            onDispose { coordinator.releaseState(key) }
        }
        val transferState by stateFlow.collectAsState()
        val resolved =
            rememberAttachmentFirstFrameCacheResolution(
                owner = coordinator,
                key = key,
                initiallyResolved = initiallyAvailable,
            ) {
                coordinator.refresh(key) {
                    withContext(Dispatchers.IO) { cold.containsAfterHydration(key) }
                }
            }
        if (resolved) {
            if (
                shouldStartAttachmentDownload(
                    transferState = transferState,
                    policyAllowsDownload = autoDownloadAllowed,
                    sourceEpoch = 1uL,
                    mine = false,
                )
            ) {
                SideEffect { remoteCalls.incrementAndGet() }
            }
            SideEffect { firstFrames.getOrPut(key, ::mutableListOf).add(transferState) }
            Text(transferState.name, Modifier.testTag(key))
        }
    }

    private fun awaitVisible(keys: List<String>) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            keys.all { key -> composeRule.onAllNodesWithTag(key).fetchSemanticsNodes().size == 1 }
        }
        keys.forEach { key -> composeRule.onAllNodesWithTag(key).assertCountEquals(1) }
    }

    /** Mounts a production card backed by a real disk cache whose first listing can be held by the test. */
    private fun productionCase(
        suffix: String,
        autoDownloadAllowed: Boolean,
        retained: Boolean = true,
    ): ProductionCase {
        val directory = Files.createTempDirectory("received-file-production-$suffix").toFile()
        productionCacheDirs += directory
        val messageIdPrefix =
            when {
                !retained -> "12"
                autoDownloadAllowed -> "11"
                else -> "10"
            }
        val messageIdHex = messageIdPrefix + "00".repeat(31)
        val fileName = "$suffix.pdf"
        val cacheKey = mediaCacheKey(ACCOUNT_REF, GROUP_ID, messageIdHex, 0)
        if (retained) {
            DiskByteCache(directory, maxBytes = 1024, keyProvider = keyProvider).put(cacheKey, ByteArray(40) { 7 })
        }
        val hydrationEntered = CountDownLatch(1)
        val releaseHydration = CountDownLatch(1)
        val coldCache =
            DiskByteCache(
                BlockingListFilesDir(directory, hydrationEntered, releaseHydration),
                maxBytes = 1024,
                keyProvider = keyProvider,
            )
        val marmotCalls = AtomicInteger(0)
        val appState = appState(coldCache, marmotCalls)
        appState.setActiveNetworkForTest()
        appState.setMediaAutoDownload(
            MediaAutoDownloadType.Document,
            MediaAutoDownloadNetwork.WiFi,
            autoDownloadAllowed,
        )
        assertEquals(autoDownloadAllowed, appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Document))
        val controller = ConversationController(appState = appState, initialGroup = group())
        val transferState = controller.attachmentTransferState(messageIdHex, 0, initiallyAvailable = false)
        return ProductionCase(
            appState = appState,
            controller = controller,
            messageIdHex = messageIdHex,
            fileName = fileName,
            retained = retained,
            reference = fileReference(fileName),
            transferState = transferState,
            marmotCalls = marmotCalls,
            hydrationEntered = hydrationEntered,
            releaseHydration = releaseHydration,
        )
    }

    private fun appState(
        diskMediaCache: DiskByteCache,
        marmotCalls: AtomicInteger,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(NoDrafts),
        accountIdHexResolver = { ACCOUNT_ID },
        accounts = listOf(runningLocalAccount(ACCOUNT_REF, ACCOUNT_ID)),
        activeAccountRef = ACCOUNT_REF,
        marmotAccessObserver = marmotCalls::incrementAndGet,
    ).also { state ->
        WhiteNoiseAppState::class.java
            .getDeclaredField("diskMediaCache")
            .apply { isAccessible = true }
            .set(state, diskMediaCache)
    }

    private fun WhiteNoiseAppState.setActiveNetworkForTest() {
        network.noteActiveNetworkSnapshot(isOnline = true, networkTypes = setOf(MediaAutoDownloadNetwork.WiFi))
    }

    private fun fileReference(fileName: String) =
        attachmentReference(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = fileName,
            mediaType = "application/pdf",
        )

    private fun group() = msgMediaGroup(GROUP_ID, "Cached file group", listOf(ACCOUNT_ID))

    private data class ProductionCase(
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
        val messageIdHex: String,
        val fileName: String,
        val retained: Boolean,
        val reference: MediaAttachmentReferenceFfi,
        val transferState: kotlinx.coroutines.flow.StateFlow<AttachmentTransferState>,
        val marmotCalls: AtomicInteger,
        val hydrationEntered: CountDownLatch,
        val releaseHydration: CountDownLatch,
    ) {
        val cardTag = fileAttachmentCardTestTag(messageIdHex, 0)
    }

    private class BlockingListFilesDir(
        private val delegate: File,
        private val hydrationEntered: CountDownLatch,
        private val releaseHydration: CountDownLatch,
    ) : File(delegate.path) {
        override fun mkdirs(): Boolean = delegate.mkdirs()

        /** Blocks the disk cache's index scan until the pending card has been tested. */
        override fun listFiles(): Array<File>? {
            hydrationEntered.countDown()
            check(releaseHydration.await(20, TimeUnit.SECONDS)) { "The test did not release disk hydration" }
            return delegate.listFiles()
        }
    }

    private companion object {
        const val ACCOUNT_REF = "cached-file-account"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val SENDER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
