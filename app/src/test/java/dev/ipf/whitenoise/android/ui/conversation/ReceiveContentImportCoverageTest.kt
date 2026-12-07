package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.media.materializeReceiveContentImageUri
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Collections
import kotlin.coroutines.CoroutineContext

/**
 * #3715: a composer image drop never blocks the main thread on the source app's provider, keeps the combined
 * attachment limit and never stages a result after its conversation lost ownership.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiveContentImportCoverageTest {
    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    // Robolectric builds the test instance before it sets up this test's application, so anything bound to the
    // application is resolved lazily from inside the test.
    private val context by lazy { ApplicationProvider.getApplicationContext<Context>() }
    private val provider = CountingImageProvider()
    private val io = StepDispatcher()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val pasteDir by lazy { File(context.cacheDir, "composer_paste") }
    private val discarded = Collections.synchronizedList(mutableListOf<Uri>())
    private val delivered = mutableListOf<ComposerImageDropResult>()
    private val dropImport by lazy {
        ComposerImageDropImport(
            scope = scope,
            resolveMime = { uri -> safeGetType(context.contentResolver, uri) },
            materialize = { uri, mime ->
                materializeReceiveContentImageUri(context, uri, mime, isAppOwnedProvider = { false })
            },
            discard = { copy ->
                discarded += copy
                pasteDir.listFiles { file -> file.name == copy.lastPathSegment }?.forEach(File::delete)
            },
            io = io,
        )
    }

    @Before
    fun registerDropSource() {
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
        // Robolectric serves openInputStream from registered suppliers, never from a provider's openFile.
        (1..MAX_DROP_INDEX).forEach { index ->
            shadowOf(context.contentResolver).registerInputStreamSupplier(dropUri(index), provider::openSource)
        }
    }

    @After
    fun cancelImports() {
        scope.cancel()
        ShadowContentResolver.reset()
        pasteDir.deleteRecursively()
    }

    @Test
    fun providerTypeAndStreamRunOffMainWhileMainKeepsRunning() {
        importDrop(listOf(dropUri(1)))

        // The provider is untouched on the calling thread, yet the main thread runs other work and reports the import.
        var sentinelRan = false
        Handler(Looper.getMainLooper()).post { sentinelRan = true }
        idleMain()
        assertTrue(sentinelRan)
        assertTrue(dropImport.isImporting)
        assertEquals(0, provider.typeCalls)

        io.runOldest()
        idleMain()
        assertEquals("type lookup runs on the io dispatcher", 1, provider.typeCalls)
        assertEquals("the stream is opened only by the queued io copy", 0, provider.openCalls)
        drain()

        assertEquals(1, provider.openCalls)
        assertFalse(dropImport.isImporting)
        val result = delivered.single()
        assertEquals(1, result.localUris.size)
        assertEquals(0, result.unreadableCount)
        assertEquals(listOf(IMAGE_BYTES.toList()), pasteDir.listFiles().orEmpty().map { it.readBytes().toList() })
    }

    @Test
    fun lateResultAfterChatChangeIsDroppedAndItsCopyDeleted() {
        var current = true

        importDrop(listOf(dropUri(1)), isCurrent = { current })
        admitFirstBatch()
        current = false
        drain()

        assertTrue(delivered.isEmpty())
        assertEquals(1, discarded.size)
        assertTrue(pasteDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun cancellingWithTheScreenStagesNothing() {
        importDrop(listOf(dropUri(1)))
        dropImport.cancel()
        drain()

        assertFalse(dropImport.isImporting)
        assertTrue(delivered.isEmpty())
        assertEquals(0, provider.openCalls)
        assertTrue(pasteDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun dropAdmitsOnlyWhatFitsTheCombinedLimit() {
        importDrop((1..3).map(::dropUri), maxItems = 3, stagedCount = { 2 })
        drain()

        val result = delivered.single()
        assertEquals(listOf(dropUri(1)), result.admission.accepted)
        assertEquals(2, result.admission.droppedCount)
        assertEquals(1, result.localUris.size)
    }

    @Test
    fun fullShelfReportsTheDropWithoutAskingTheProvider() {
        importDrop((1..3).map(::dropUri), maxItems = 2, stagedCount = { 2 })
        drain()

        val result = delivered.single()
        assertTrue(result.admission.accepted.isEmpty())
        assertEquals(3, result.admission.droppedCount)
        assertEquals(0, provider.typeCalls)
    }

    @Test
    fun concurrentDropsShareTheLimitThroughReservations() {
        importDrop(listOf(dropUri(1), dropUri(2)), maxItems = 2)
        admitFirstBatch()
        importDrop(listOf(dropUri(3)), maxItems = 2)
        // Run only the second drop's io steps while the first batch's copy is still queued.
        while (delivered.isEmpty()) {
            io.runNewest()
            idleMain()
        }

        // The second drop is refused while the first still holds both slots.
        val refused = delivered.single()
        assertTrue(refused.localUris.isEmpty())
        assertEquals(1, refused.admission.droppedCount)

        drain()
        assertEquals(2, delivered.sumOf { it.localUris.size })
    }

    @Test
    fun shelfFilledDuringCopyTrimsTheResultAndDeletesTheExtraCopy() {
        var staged = 0

        importDrop(listOf(dropUri(1), dropUri(2)), maxItems = 2, stagedCount = { staged })
        admitFirstBatch()
        staged = 1
        drain()

        val result = delivered.single()
        assertEquals(1, result.localUris.size)
        assertEquals(1, result.admission.accepted.size)
        assertEquals(1, result.admission.droppedCount)
        assertEquals(1, discarded.size)
        assertEquals(1, pasteDir.listFiles().orEmpty().size)
    }

    /** The synchronous receive-content decision must not reach a provider; the screen must not copy inline. */
    @Test
    fun receiverAndScreenKeepProviderIpcOffTheCallback() {
        val pills =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerPills.kt")
        val receiver = pills.functionBody("onReceive")
        listOf("safeGetType", "contentResolver", "openInputStream", "getType").forEach { call ->
            assertFalse("receive-content listener calls $call", call in receiver)
        }
        val screen =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt") +
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationBottomBarSlot.kt")
        assertFalse(screen.contains("materializeReceiveContentImageUri"))
        assertTrue(screen.contains("attachments.imageDropImport.import("))
    }

    private fun importDrop(
        uris: List<Uri>,
        maxItems: Int = 10,
        stagedCount: () -> Int = { 0 },
        isCurrent: () -> Boolean = { true },
    ) = dropImport.import(uris, maxItems, stagedCount, isCurrent) { delivered += it }

    /** Runs the type lookup so the main thread admits the batch; its copy stays queued on [io]. */
    private fun admitFirstBatch() {
        io.runOldest()
        idleMain()
        assertEquals(0, provider.openCalls)
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun drain() {
        idleMain()
        while (io.tasks.isNotEmpty()) {
            io.runOldest()
            idleMain()
        }
    }

    private fun dropUri(index: Int): Uri = Uri.parse("content://$AUTHORITY/images/$index")

    /** Queues io work so each test decides when the provider is touched; nothing runs on a real thread. */
    private class StepDispatcher : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks += block
        }

        fun runOldest() = tasks.removeFirst().run()

        fun runNewest() = tasks.removeLast().run()
    }

    /** A source app's provider that counts its type lookups and stream opens. */
    private class CountingImageProvider : ContentProvider() {
        var typeCalls = 0
        var openCalls = 0

        override fun onCreate() = true

        override fun getType(uri: Uri): String {
            typeCalls += 1
            return "image/png"
        }

        fun openSource(): InputStream {
            openCalls += 1
            return ByteArrayInputStream(IMAGE_BYTES)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0
    }

    private companion object {
        const val AUTHORITY = "dev.test.dropsource"
        const val MAX_DROP_INDEX = 3
        val IMAGE_BYTES = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
    }
}
