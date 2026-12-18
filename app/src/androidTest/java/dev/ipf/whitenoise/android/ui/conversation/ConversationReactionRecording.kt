package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.waitUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val REACTION = "👍"
private const val REACTION_TIMEOUT_MS = 5_000L

/** The real menu and optimistic controller mutate only the synthetic account. */
internal fun ConversationSendMotionDeviceTest.recordReactionChanges() {
    val calls = CopyOnWriteArrayList<List<Any?>>()
    val fixture = SendMotionTranscript(reactionRuntime = reactionRuntime(calls))
    val controller = fixture.controller
    val height = AtomicInteger()
    record("reactionChanges", { ReactionRows(controller, height) }, fixture) { mark ->
        val row = By.textContains("Trail marker 59")
        node(row)
        SystemClock.sleep(SEND_SETTLE_MS)
        val baseline = height.get()
        assertTrue(baseline > 0)
        val target = fixture.reactionTarget
        val owner = listOf(controller.boundAccountRef, controller.group.groupIdHex, target, REACTION)
        mark("openAdd")
        hold(row)
        mark("addFirst")
        node(By.desc(REACTION)).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        // Elapsed time does not show that the native call or the measured height landed.
        waitUntil(REACTION_TIMEOUT_MS) { calls.size == 1 && height.get() > baseline }
        assertEquals(listOf(listOf("reactToMessage") + owner), calls.toList())
        scenario.scenario.onActivity {
            assertEquals(REACTION, controller.reactions[target]?.single()?.emoji)
            assertTrue("The first pill must add height", height.get() > baseline)
        }
        mark("openRemove")
        hold(row)
        mark("removeLast")
        node(By.desc(REACTION)).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        waitUntil(REACTION_TIMEOUT_MS) { calls.size == 2 && height.get() == baseline }
        assertEquals(2, calls.size)
        assertEquals(listOf("unreactFromMessageMatching") + owner, calls.last())
        scenario.scenario.onActivity {
            assertTrue(controller.reactions[target].isNullOrEmpty())
            assertEquals(baseline, height.get())
        }
    }
}

/** Stub only the native boundary and retain the actual target and emoji of both commits. */
private fun reactionRuntime(calls: MutableList<List<Any?>>): AppMarmotRuntime {
    val api = MarmotInterface::class.java
    val native =
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "reaction-recording"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "messageReactions" -> emptyList<TimelineUserReactionFfi>()
                "reactToMessage", "unreactFromMessageMatching" -> {
                    calls.add(listOf(name) + args.orEmpty().take(4))
                    SendSummaryFfi(
                        1u,
                        listOf("ef".repeat(32)),
                        SendAcceptDispositionFfi.PUBLISHED,
                        SendMaintenanceDispositionFfi.READY,
                    )
                }
                else -> null
            }
        } as MarmotInterface
    return AppMarmotRuntime("synthetic", native)
}

/** Bind three adjacent production rows without a preference-backed recent emoji owner. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionRows(
    controller: ConversationController,
    height: AtomicInteger,
) {
    val rows = controller.timeline
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        for (index in rows.size - 3 until rows.size) {
            var menuOpen by remember { mutableStateOf(false) }
            TimelineRow(
                item = rows[index],
                older = rows.getOrNull(index - 1),
                newer = rows.getOrNull(index + 1),
                transcriptLocale = Locale.US,
                entryUnreadCount = 0,
                entryUnreadDividerRetired = true,
                entryFirstUnreadMessageId = null,
                onMeasured = { _, px -> if (index == rows.size - 2) height.set(px) },
                controller = controller,
                appState = controller.appState,
                highlighted = false,
                selectionMode = false,
                textSelectionMode = false,
                onTextSelectionModeChange = {},
                onTextSelectionBoundsChange = {},
                batchSelectable = true,
                selected = false,
                onToggleSelection = {},
                rangeDragActive = false,
                onDragSelectionStart = {},
                onDragSelection = { false },
                onDragSelectionEnd = {},
                onDragSelectionCancel = {},
                quickReactionEmojis = listOf(REACTION, "❤️"),
                recentEmojis = emptyList(),
                onEmojiUsed = {},
                isActionMenuOpen = menuOpen,
                onActionMenuOpenChange = { menuOpen = it },
                onQuickReactionsSave = {},
                onReplyPreviewClick = {},
                composerGate = ComposerGate.COMPOSER,
                collapseLongMessages = true,
            )
        }
    }
}
