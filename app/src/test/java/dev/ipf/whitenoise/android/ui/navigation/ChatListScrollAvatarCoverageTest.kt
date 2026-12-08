package dev.ipf.whitenoise.android.ui.navigation

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.SavedStateHandle
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.chats.CHAT_ROW_AVATAR_SIZE
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Flings the production chat list over rows whose stored pictures MDK holds and checks every visible row frame for
 * the row's picture. The gate holds every MDK read once the list has prepared its rows, so only pixels already in
 * memory can show. The longer scenarios count placeholder row frames for local measurement and run only with
 * AVATAR_SCROLL_EVAL=1; each writes its counts to build/avatar-eval.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListScrollAvatarCoverageTest {
    @get:Rule val rule = createComposeRule()

    private var rowCount = GATE_ROWS

    @After
    fun clearPixels() {
        AvatarImageLoader.clear()
    }

    @Test
    fun distinctRowColors() {
        for (count in listOf(GATE_ROWS, EVAL_ROWS)) {
            rowCount = count
            val colors = (0 until count).map { rgb(rowColor(it)) }
            for (row in colors.indices) {
                val accepted = colors.indices.filter { isBlendOf(colors[it], colors[row]) }
                assertEquals("only row $row's own colour matches it among $count rows", listOf(row), accepted)
            }
        }
    }

    @Test
    fun preparedRowsDrawTheirPictureOnEveryVisibleFrame() {
        val stats = evaluate(GATE_ROWS, GATE_SWIPES, Settle.PREPARED, holdAfterSettle = true)

        assertTrue("the flings reach the end of the list", stats.deepest >= GATE_ROWS - 2)
        assertEquals("visible row frames without their picture", 0, stats.placeholderRowFrames)
    }

    /** After the list settles, every MDK read is held: only pixels already prepared in memory or on disk can show. */
    @Test
    fun settledFlingWithHeldReads() = measure("settled_held", Settle.TIMED, holdAfterSettle = true)

    /** As [settledFlingWithHeldReads], after the list was scrolled through once, as by a user who has seen every row. */
    @Test
    fun seenListFlingWithHeldReads() = measure("seen_held", Settle.PREPARED, holdAfterSettle = true)

    /** Fling right after the list opens while reads answer with a realistic local delay. */
    @Test
    fun immediateFlingWithLocalReadLatency() = measure("immediate", Settle.NONE, holdAfterSettle = false)

    /** The list settles, then flings with realistic read latency (no hold). */
    @Test
    fun settledFlingWithLocalReadLatency() = measure("settled_latency", Settle.TIMED, holdAfterSettle = false)

    private enum class Settle { NONE, TIMED, PREPARED }

    private fun measure(
        scenario: String,
        settle: Settle,
        holdAfterSettle: Boolean,
    ) {
        assumeTrue(System.getenv("AVATAR_SCROLL_EVAL") == "1")
        val stats = evaluate(EVAL_ROWS, EVAL_SWIPES, settle, holdAfterSettle)
        val line =
            "AVATAR_EVAL scenario=$scenario rows=$EVAL_ROWS row_frames=${stats.rowFrames} " +
                "placeholder_row_frames=${stats.placeholderRowFrames} rows_entered=${stats.entered} " +
                "first_frame_placeholders=${stats.firstFramePlaceholders} max_placeholder_run=${stats.maxRun} " +
                "deepest_row=${stats.deepest} reads=${stats.reads}"
        println(line)
        File("build/avatar-eval").apply { mkdirs() }.resolve("$scenario.txt").writeText(line + "\n")
    }

    private fun evaluate(
        rowCount: Int,
        swipes: Int,
        settle: Settle,
        holdAfterSettle: Boolean,
    ): Stats {
        AvatarImageLoader.clear()
        this.rowCount = rowCount
        warmNativeBufferClasses()
        val hold = AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        val fixture =
            ReturnFixture(
                rowCount = rowCount,
                avatarAssetForRow = { asset(it.groupIdHex) },
                readAvatars = { references ->
                    if (hold.get()) release.await()
                    delay(READ_DELAY_MS)
                    references.map(::storedAvatar)
                },
            )
        val holder = MainShellStateHolder(fixture.appState, SavedStateHandle())
        val controller = holder.chatsController(ACCOUNT, fixture.appState.runtimeGeneration)
        val mounted = mutableStateOf(true)
        fixture.appState.setAppInForeground(true)
        // Swipes back past the top would arm pull-to-unread, which hides every row and is not avatar latency.
        fixture.appState.swipePreferences.setPullUnread(false)
        rule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme(darkTheme = false) {
                    MainShell(fixture.appState, holder)
                }
            }
        }
        val stats = Stats()
        try {
            rule.waitUntil(LOAD_TIMEOUT_MS) {
                rule.waitForIdle()
                controller.items.size == fixture.rows.size && !controller.isLoading
            }
            rule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + 50L)
            settle(settle, fixture)
            if (holdAfterSettle) {
                hold.set(true)
                // Only memory may answer from here: the display copies on disk are retired too.
                fixture.appState.displayAvatars.clearAccount(ACCOUNT)
            }
            rule.mainClock.autoAdvance = false
            val list = rule.onNodeWithTag("chats.list")
            repeat(swipes) { swipe -> fling(list, stats, towardsEnd = swipe < swipes / 2) }
        } finally {
            release.complete(Unit)
            rule.mainClock.autoAdvance = true
            rule.runOnIdle {
                mounted.value = false
                holder.release()
            }
            rule.waitForIdle()
        }
        stats.reads = fixture.avatarReads.get()
        return stats
    }

    private fun settle(
        settle: Settle,
        fixture: ReturnFixture,
    ) {
        when (settle) {
            Settle.NONE -> return
            Settle.TIMED -> {
                var waited = 0L
                while (waited < SETTLE_MS) {
                    rule.mainClock.advanceTimeBy(SETTLE_STEP_MS)
                    Thread.sleep(SETTLE_STEP_MS)
                    waited += SETTLE_STEP_MS
                }
            }
            Settle.PREPARED -> {
                val edge = CHAT_ROW_AVATAR_SIZE.value.roundToInt()
                val keys = fixture.rows.map { checkNotNull(asset(it.groupIdHex).cacheKey(ACCOUNT)) }
                // Only rows near the viewport decode, so first scroll through the list once, as a user who has seen
                // every row has, letting each stretch decode before moving on.
                val list = rule.onNodeWithTag("chats.list")
                for (index in keys.indices step PREPARE_STEP_ROWS) {
                    list.performScrollToIndex(index)
                    val reached = keys.take(index + PREPARE_STEP_ROWS)
                    rule.waitUntil(LOAD_TIMEOUT_MS) { reached.all { ChatRowAvatarPixels.contains(it, edge) } }
                }
                list.performScrollToIndex(0)
                rule.waitUntil(LOAD_TIMEOUT_MS) { keys.all { ChatRowAvatarPixels.contains(it, edge) } }
            }
        }
        rule.waitForIdle()
    }

    private fun storedAvatar(reference: String): AvatarBytesFfi {
        val bytes = avatarPng(rowColor(reference.removePrefix(REFERENCE_PREFIX)))
        return AvatarBytesFfi(
            reference,
            AvatarAvailabilityFfi.READY,
            1uL,
            bytes.size.toULong(),
            false,
            bytes,
            "image/png",
            SOURCE_EDGE.toUInt(),
            SOURCE_EDGE.toUInt(),
        )
    }

    private class Stats {
        var rowFrames = 0
        var placeholderRowFrames = 0
        var entered = 0
        var firstFramePlaceholders = 0
        var maxRun = 0
        var deepest = -1
        var reads = 0
        val visibleLast = mutableSetOf<String>()
        val runs = mutableMapOf<String, Int>()
    }

    private fun sampleFrame(stats: Stats) {
        rule.waitForIdle()
        val listBounds = rule.onNodeWithTag("chats.list").fetchSemanticsNode().boundsInRoot
        val rows =
            rule
                .onAllNodesWithTagPrefix("chat.row.")
                // Rows the lazy list keeps composed off screen are not placed and keep their last position.
                .filter { node -> node.layoutInfo.isPlaced }
                .map { node ->
                    val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
                    // Unclipped, so a row scrolled past an edge is not mistaken for a short row inside it.
                    tag.removePrefix("chat.row.") to Rect(node.positionInRoot, node.size.toSize())
                }.mapNotNull { (id, bounds) ->
                    val visible = bounds.intersect(listBounds)
                    // A row counts once its avatar shows through the list's edge fade; see ROW_ENTRY_PX.
                    if (visible.height >= ROW_ENTRY_PX && visible.width > 0f) id to visible else null
                }
        val now = rows.map { it.first }.toSet()
        // A row that left the screen starts a new placeholder run when it comes back.
        stats.runs.keys.retainAll(now)
        stats.visibleLast.retainAll(now)
        if (rows.isEmpty()) return
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        for ((id, visible) in rows) {
            val placeholder = !hasAvatarPixels(pixels, visible, rowColor(id))
            stats.rowFrames++
            val index = rowIndexOf(id)
            if (index > stats.deepest) stats.deepest = index
            val firstFrame = id !in stats.visibleLast
            if (firstFrame) stats.entered++
            if (placeholder) {
                stats.placeholderRowFrames++
                if (firstFrame) stats.firstFramePlaceholders++
                val run = (stats.runs[id] ?: 0) + 1
                stats.runs[id] = run
                if (run > stats.maxRun) stats.maxRun = run
            } else {
                stats.runs.remove(id)
            }
        }
        stats.visibleLast.clear()
        stats.visibleLast.addAll(now)
    }

    /** Drags one frame at a time, sampling every frame of the drag and of the fling that follows its release. */
    private fun fling(
        list: SemanticsNodeInteraction,
        stats: Stats,
        towardsEnd: Boolean,
    ) {
        val step = if (towardsEnd) -DRAG_STEP_PX else DRAG_STEP_PX
        list.performTouchInput { down(Offset(width / 2f, if (towardsEnd) height * 0.85f else height * 0.15f)) }
        repeat(DRAG_FRAMES) {
            list.performTouchInput { moveBy(Offset(0f, step), delayMillis = FRAME_MS) }
            Thread.sleep(FRAME_MS)
            sampleFrame(stats)
        }
        list.performTouchInput { up() }
        repeat(FRAMES_PER_SWIPE) {
            rule.mainClock.advanceTimeByFrame()
            Thread.sleep(FRAME_MS)
            sampleFrame(stats)
        }
    }

    /**
     * True when the row's avatar area shows its own picture. The list fades rows toward its edges, so a pixel also
     * counts when it is the row's colour blended with a grey background, as long as the picture is clearly there.
     */
    private fun hasAvatarPixels(
        pixels: PixelMap,
        visible: Rect,
        color: Int,
    ): Boolean {
        val target = rgb(color)
        val left = visible.left.toInt().coerceAtLeast(0)
        val right = minOf(pixels.width, left + AVATAR_SCAN_WIDTH_PX)
        var matching = 0
        for (y in visible.top.toInt().coerceAtLeast(0) until minOf(pixels.height, visible.bottom.toInt()) step 2) {
            for (x in left until right step 2) {
                val pixel = pixels[x, y]
                if (isBlendOf(floatArrayOf(pixel.red, pixel.green, pixel.blue), target)) {
                    matching++
                    if (matching > MIN_MATCHING) return true
                }
            }
        }
        return false
    }

    private fun rgb(color: Int) =
        floatArrayOf(
            Color.red(color) / CHANNEL_MAX,
            Color.green(color) / CHANNEL_MAX,
            Color.blue(color) / CHANNEL_MAX,
        )

    private fun isBlendOf(
        pixel: FloatArray,
        target: FloatArray,
    ): Boolean {
        val high = target.indices.maxBy { target[it] }
        val low = target.indices.minBy { target[it] }
        val alpha = (pixel[high] - pixel[low]) / (target[high] - target[low])
        if (alpha < MIN_VISIBLE_ALPHA || alpha > 1f + COLOR_TOLERANCE) return false
        val grey = if (alpha >= 1f - COLOR_TOLERANCE) 0f else (pixel[high] - alpha * target[high]) / (1f - alpha)
        return target.indices.all { channel ->
            abs(pixel[channel] - (grey * (1f - alpha) + alpha * target[channel])) < COLOR_TOLERANCE
        }
    }

    /**
     * One hue per row, spread evenly over the circle and permuted so neighbouring rows differ widely. The closest pair
     * is a full turn over [rowCount] apart, which [distinctRowColors] checks against the matcher.
     */
    private fun rowColor(index: Int): Int {
        val hue = ((index * HUE_STRIDE) % rowCount) * FULL_TURN / rowCount
        return Color.HSVToColor(floatArrayOf(hue, ROW_SATURATION, ROW_VALUE))
    }

    private fun rowColor(groupId: String): Int = rowColor(rowIndexOf(groupId))

    /**
     * [ReturnFixture] names row n's group by repeating the hex byte n + [ROW_ID_BASE], so the id alone gives n; its
     * last row takes the shared test group id.
     */
    private fun rowIndexOf(groupId: String): Int =
        if (groupId == ConversationTimelineTestIds.GROUP_ID) {
            rowCount - 1
        } else {
            groupId.take(2).toInt(HEX_RADIX) - ROW_ID_BASE
        }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTagPrefix(prefix: String) =
        onAllNodes(
            SemanticsMatcher("testTag starts with $prefix") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
            },
            useUnmergedTree = true,
        ).fetchSemanticsNodes()

    private fun asset(groupId: String) =
        AvatarAssetFfi(
            groupId,
            "$REFERENCE_PREFIX$groupId",
            AvatarAvailabilityFfi.READY,
            AvatarAcquisitionStateFfi.IDLE,
            1uL,
            1_024uL,
        )

    /**
     * Robolectric's native graphics resolve their java.nio classes once, on first buffer use. Doing that here, on the
     * test thread, keeps a background decode from resolving them first and aborting the test process.
     */
    private fun warmNativeBufferClasses() {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsToBuffer(java.nio.ByteBuffer.allocate(bitmap.byteCount))
        bitmap.recycle()
    }

    private fun avatarPng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(SOURCE_EDGE, SOURCE_EDGE, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        const val REFERENCE_PREFIX = "eval-"
        const val HUE_STRIDE = 7
        const val CHANNEL_MAX = 255f
        const val HEX_RADIX = 16
        const val ROW_ID_BASE = 10
        const val FULL_TURN = 360f
        const val ROW_SATURATION = 0.9f
        const val ROW_VALUE = 0.9f
        const val MIN_VISIBLE_ALPHA = 0.25f
        const val DRAG_STEP_PX = 60f
        const val DRAG_FRAMES = 8
        const val GATE_ROWS = 40
        const val GATE_SWIPES = 4
        const val PREPARE_STEP_ROWS = 8
        const val EVAL_ROWS = 120
        const val EVAL_SWIPES = 12
        const val SOURCE_EDGE = 512
        const val READ_DELAY_MS = 12L
        const val LOAD_TIMEOUT_MS = 20_000L
        const val SETTLE_MS = 4_000L
        const val SETTLE_STEP_MS = 100L
        const val FRAMES_PER_SWIPE = 45
        const val FRAME_MS = 16L
        const val AVATAR_SCAN_WIDTH_PX = 90
        const val MIN_MATCHING = 16

        // A 68 dp row centres its 52 dp avatar, and the list fades its last 28 dp. With 24 px of the row on screen,
        // the avatar's leading edge is 16 px in and its first 9 px are at least a quarter opaque; earlier frames show
        // a sliver too faint for any picture to be told apart from a placeholder.
        const val ROW_ENTRY_PX = 24f
        const val COLOR_TOLERANCE = 0.03f
    }
}
