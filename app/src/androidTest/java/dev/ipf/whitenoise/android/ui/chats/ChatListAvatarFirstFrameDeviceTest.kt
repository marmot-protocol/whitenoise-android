package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.replacePresentedChatRows
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Drags the production chat list at fling speed on hardware over rows whose pictures sit only in the in-memory row
 * tier ([ChatRowAvatarPixels]), and checks that every visible row frame shows its own picture. No MarmotKit runtime
 * exists, so each row's own full load fails and only the tier's copy can draw. One row is left out of the tier as a
 * negative control: it must be seen as a placeholder, which proves the sampler can fail.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ChatListAvatarFirstFrameDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ChatsController
    private var mounted by mutableStateOf(true)
    private var previousAnimationScale: String? = null
    private var edgePx = 0

    /** Builds the runtime-less state, applies rows that carry a stored avatar asset, and seeds the row tier. */
    @Before
    fun prepareRowsAndTier() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
        val context = rule.activity
        previousAnimationScale =
            Settings.Global.getString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        check(Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f))
        context
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        ChatRowAvatarPixels.evictStoredAvatars { true }
        edgePx = with(rule.density) { CHAT_ROW_AVATAR_SIZE.roundToPx() }
        rule.runOnUiThread {
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(DiscardedDrafts),
                    accountIdHexResolver = { null },
                    accounts = listOf(AccountSummaryFfi(ACCOUNT, "a0".repeat(32), true, false, false, true, false)),
                    activeAccountRef = ACCOUNT,
                )
            state.swipePreferences.setPullUnread(false)
            controller = ChatsController(state, ACCOUNT) { _, _ -> emptyList() }
            controller.replacePresentedChatRows((0 until ROWS).map(::presentedRow), null)
            controller.recompute(false)
        }
        rule.waitUntil(LOAD_TIMEOUT_MS) { controller.items.size == ROWS }
        seedTier()
    }

    /** Releases the mounted screen and its controller, empties the tier and restores the animation setting. */
    @After
    fun releaseFixture() {
        try {
            rule.mainClock.autoAdvance = true
            ChatRowAvatarPixels.evictStoredAvatars { true }
            if (::controller.isInitialized) {
                rule.runOnUiThread { mounted = false }
                rule.waitForIdle()
                rule.runOnUiThread { controller.onCleared() }
            }
        } finally {
            try {
                Settings.Global.putString(
                    rule.activity.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    previousAnimationScale,
                )
            } finally {
                InstrumentationRegistry.getInstrumentation().uiAutomation.dropShellPermissionIdentity()
            }
        }
    }

    /** Each row's hue is told apart from every other row's by the pixel matcher. */
    @Test
    fun rowColoursAreDistinct() {
        val colors = (0 until ROWS).map { rgb(rowColor(it)) }
        for (row in colors.indices) {
            val accepted = colors.indices.filter { isBlendOf(colors[it], colors[row]) }
            assertEquals("only row $row's own colour matches it among $ROWS rows", listOf(row), accepted)
        }
    }

    /** Every row with a tier copy draws it on every visible frame; the row without one is seen as a placeholder. */
    @Test
    fun seededRowsDrawTheirPictureOnEveryVisibleFrame() {
        val withAsset = controller.items.count { it.selectedAvatarAsset != null }
        assertEquals("rows carry a renderable stored avatar", ROWS, withAsset)
        render()
        val held = rowKeys().map { ChatRowAvatarPixels.contains(it, edgePx) }
        assertEquals("the tier holds every seeded key", ROWS - 1, held.count { it })
        assertTrue("the control key is absent from the tier", !held[CONTROL_ROW])
        rule.mainClock.autoAdvance = false
        val list = rule.onNodeWithTag("chats.list")
        val stats = Stats()
        sampleFrame(stats)
        // Drags stop a viewport short of either end, so no overscroll effect runs between the sampled frames.
        var drags = 0
        while (stats.bottom + stats.visible < ROWS - 1 && drags < MAX_DRAGS) {
            drag(list, stats, towardsEnd = true)
            drags++
        }
        while (stats.top - stats.visible > 0 && drags < 2 * MAX_DRAGS) {
            drag(list, stats, towardsEnd = false)
            drags++
        }
        assertTrue("the drags pass the control row, deepest row ${stats.deepest}", stats.deepest > CONTROL_ROW)
        assertTrue("rows were sampled", stats.rowFrames > 0)
        assertEquals("visible row frames without their picture", 0, stats.placeholderRowFrames)
        assertTrue("the unseeded control row was sampled", stats.controlFrames > 0)
        assertTrue("the sampler detects the unseeded control row as a placeholder", stats.controlPlaceholderFrames > 0)
    }

    /** Composes the same screen the app mounts, without creating a native account. */
    private fun render() {
        rule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface {
                    if (mounted) {
                        ChatsScreen(
                            appState = state,
                            controller = controller,
                            onOpenSettings = {},
                            onOpenGroup = { _, _, _, _ -> },
                            selectedFolderId = null,
                            onSelectFolder = {},
                            globalSearchState = GlobalSearchState(),
                            onGlobalSearchStateChange = {},
                        )
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        rule.waitForIdle()
    }

    /** Publishes a solid, row-sized image in each row's own hue for every row but the control. */
    private fun seedTier() {
        val epoch = ChatRowAvatarPixels.epoch()
        rowKeys().forEachIndexed { index, key ->
            if (index == CONTROL_ROW) return@forEachIndexed
            val bitmap = Bitmap.createBitmap(edgePx, edgePx, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(rowColor(index))
            assertTrue("tier accepts row $index", ChatRowAvatarPixels.put(key, bitmap.asImageBitmap(), edgePx, epoch))
        }
    }

    private fun rowKeys(): List<String> = (0 until ROWS).map { checkNotNull(asset(groupId(it)).cacheKey(ACCOUNT)) }

    private class Stats {
        var rowFrames = 0
        var placeholderRowFrames = 0
        var controlFrames = 0
        var controlPlaceholderFrames = 0
        var deepest = -1
        var top = 0
        var bottom = 0
        var visible = 0
    }

    /** Captures the screen once and judges every visible row's avatar area against that row's own hue. */
    private fun sampleFrame(stats: Stats) {
        rule.waitForIdle()
        val listBounds = rule.onNodeWithTag("chats.list").fetchSemanticsNode().boundsInRoot
        val entryPx = with(rule.density) { ROW_ENTRY.dp.toPx() }
        val rows =
            rule
                .onAllNodes(
                    SemanticsMatcher("testTag starts with chat.row.") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(ROW_TAG) == true
                    },
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
                // Rows the lazy list keeps composed off screen are not placed and keep their last position.
                .filter { it.layoutInfo.isPlaced }
                .mapNotNull { node ->
                    val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
                    val id = tag.removePrefix(ROW_TAG)
                    // Unclipped, so a row scrolled past an edge is not mistaken for a short row inside it.
                    val visible = Rect(node.positionInRoot, node.size.toSize()).intersect(listBounds)
                    if (visible.height >= entryPx && visible.width > 0f) id to visible else null
                }
        if (rows.isEmpty()) return
        val indices = rows.map { rowIndexOf(it.first) }
        stats.top = indices.min()
        stats.bottom = indices.max()
        stats.visible = rows.size
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        for ((id, visible) in rows) {
            val index = rowIndexOf(id)
            val placeholder = !hasAvatarPixels(pixels, visible, rowColor(index))
            if (index == CONTROL_ROW) {
                stats.controlFrames++
                if (placeholder) stats.controlPlaceholderFrames++
                continue
            }
            stats.rowFrames++
            if (placeholder) stats.placeholderRowFrames++
            if (index > stats.deepest) stats.deepest = index
        }
    }

    /**
     * Drags most of the list's height at fling speed, one sampled frame per move, then holds the pointer still for
     * sampled frames so it lifts with no fling left to run.
     */
    private fun drag(
        list: SemanticsNodeInteraction,
        stats: Stats,
        towardsEnd: Boolean,
    ) {
        val sign = if (towardsEnd) -1f else 1f
        list.performTouchInput {
            down(Offset(width / 2f, if (towardsEnd) height * DRAG_EDGE else height * (1f - DRAG_EDGE)))
        }
        repeat(DRAG_FRAMES) {
            list.performTouchInput {
                moveBy(Offset(0f, sign * height * DRAG_SPAN / DRAG_FRAMES), delayMillis = FRAME_MS)
            }
            Thread.sleep(FRAME_MS)
            sampleFrame(stats)
        }
        // The finger holds still before lifting so the list does not fling past the sampled frames. Rows only move
        // on the first held frame, so the rest are not sampled.
        repeat(HOLD_FRAMES) { held ->
            list.performTouchInput { move(delayMillis = FRAME_MS) }
            Thread.sleep(FRAME_MS)
            if (held == 0) sampleFrame(stats)
        }
        list.performTouchInput { up() }
        rule.mainClock.advanceTimeByFrame()
        sampleFrame(stats)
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
        val scanWidth = with(rule.density) { AVATAR_SCAN_WIDTH.dp.roundToPx() }
        val right = minOf(pixels.width, left + scanWidth)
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

    /** One hue per row, spread evenly over the circle and permuted so neighbouring rows differ widely. */
    private fun rowColor(index: Int): Int {
        val hue = ((index * HUE_STRIDE) % ROWS) * FULL_TURN / ROWS
        return Color.HSVToColor(floatArrayOf(hue, ROW_SATURATION, ROW_VALUE))
    }

    /** Row n's group id repeats the hex byte n + [ROW_ID_BASE], so the id alone names the row. */
    private fun groupId(index: Int) = "%02x".format(index + ROW_ID_BASE).repeat(GROUP_ID_BYTES)

    private fun rowIndexOf(groupId: String) = groupId.take(2).toInt(HEX_RADIX) - ROW_ID_BASE

    /** The stored avatar MDK would name for the row; its cache key is the one the row tier is keyed by. */
    private fun asset(groupId: String) =
        AvatarAssetFfi(
            groupId,
            "$REFERENCE_PREFIX$groupId",
            AvatarAvailabilityFfi.READY,
            AvatarAcquisitionStateFfi.IDLE,
            1uL,
            1_024uL,
        )

    /** A presented group row whose selected presentation names a stored avatar, as MDK's window frames do. */
    private fun presentedRow(index: Int): PresentedChatRowFfi {
        val row = chatRow(groupId(index), "Group $index", (ROWS - index).toULong())
        return PresentedChatRowFfi(
            draftVersion = null,
            preview = SelectedChatPreviewFfi.Empty,
            actions = noRowActions(),
            row = row,
            avatarAsset = asset(row.groupIdHex),
            presentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal(row.title),
                    avatar = SelectedAvatarFfi.RemoteImage("https://example.invalid/avatar", row.title),
                    titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                    avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
        )
    }

    private fun noRowActions() =
        ChatListRowActionsFfi(
            canMarkRead = false,
            canMarkUnread = false,
            canPin = false,
            canUnpin = false,
            canMute = false,
            canUnmute = false,
            canArchive = false,
            canRestore = false,
            canStartLeave = false,
            canDeleteLocal = false,
        )

    /** A stable member group row with the given activity time and no messages. */
    private fun chatRow(
        groupId: String,
        name: String,
        activity: ULong,
    ) = ChatListRowFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        unreadMentionCount = 0uL,
        unreadMention = false,
        groupIdHex = groupId,
        archived = false,
        pendingConfirmation = false,
        title = name,
        groupName = name,
        avatarUrl = null,
        avatar = null,
        lastMessage = null,
        unreadCount = 0uL,
        hasUnread = false,
        firstUnreadMessageIdHex = null,
        lastReadMessageIdHex = null,
        lastReadTimelineAt = null,
        conversationCreatedAt = activity,
        activitySortAt = activity,
        updatedAt = activity,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        manuallyMarkedUnread = false,
        conversationKind = ChatConversationKindFfi.GROUP,
        muted = false,
        mutedUntilMs = null,
        pinned = false,
        pinnedPosition = null,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
    )

    /** The fixture cannot read or persist a personal draft. */
    private object DiscardedDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT = "avatar-first-frame-device"
        const val ROW_TAG = "chat.row."
        const val REFERENCE_PREFIX = "eval-"
        const val ROWS = 40
        const val CONTROL_ROW = 20
        const val MAX_DRAGS = 8
        const val HUE_STRIDE = 7
        const val CHANNEL_MAX = 255f
        const val HEX_RADIX = 16
        const val ROW_ID_BASE = 10
        const val GROUP_ID_BYTES = 32
        const val FULL_TURN = 360f
        const val ROW_SATURATION = 0.9f
        const val ROW_VALUE = 0.9f
        const val MIN_VISIBLE_ALPHA = 0.25f
        const val COLOR_TOLERANCE = 0.03f
        const val DRAG_EDGE = 0.9f
        const val DRAG_SPAN = 0.75f
        const val DRAG_FRAMES = 10
        const val HOLD_FRAMES = 8
        const val FRAME_MS = 16L
        const val LOAD_TIMEOUT_MS = 20_000L
        const val AVATAR_SCAN_WIDTH = 90
        const val MIN_MATCHING = 16

        // Row geometry is in dp here, where the Robolectric gate (160 dpi) counts pixels: a 68 dp row centres its
        // 52 dp avatar and the list fades its last 28 dp, so 24 dp of the row on screen already shows the avatar's
        // leading edge through the fade.
        const val ROW_ENTRY = 24
    }
}
