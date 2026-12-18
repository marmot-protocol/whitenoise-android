@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.chats

import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification of Wave 8 chat folder switching: exercises production
 * [ChatFolderPills] gliding selection capsule and [rememberChatFolderTransition] edge-to-edge
 * directional horizontal slide across populated folders, empty folders, backward switches, and
 * rapid reversals and third-folder selections on AMOLED.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ChatFolderSwitchMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val selections = mutableListOf<Pair<String?, Long>>()

    /** Exercises forward, empty-folder, backward and interrupted folder switches at real speed. */
    @Test
    fun chatFolderSwitchesAnimateSmoothlyOnDevice() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        scenario.scenario.traceMotionFrames("chat_folders") { mark ->
            mark("mount")
            mountShowcase(mark)
            exerciseSwitches(device)
        }
    }

    /** Compare uninterrupted switches with a reversal and a change to a third folder. */
    private fun exerciseSwitches(device: UiDevice) {
        assertNotNull(device.wait(Until.findObject(By.text("Design sync")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        tapFolder(device, chatListFilterChipTag("groups"))
        assertNotNull(device.wait(Until.findObject(By.text("Core protocol")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        tapFolder(device, chatListFilterChipTag("work"))
        assertNotNull(device.wait(Until.findObject(By.text("Release checklist")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        tapFolder(device, chatListFilterChipTag("unread"))
        assertNotNull(device.wait(Until.findObject(By.text("You're all caught up")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        tapFolder(device, chatListFilterChipTag("work"))
        assertNotNull(device.wait(Until.findObject(By.text("Release checklist")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        tapFolder(device, CHAT_LIST_FILTER_CHIP_ALL_TAG)
        assertNotNull(device.wait(Until.findObject(By.text("Design sync")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        interruptSlide(device, "work", "home", REVERSAL_DELAY_MS, "Design sync")
        interruptSlide(device, "groups", "work", RETARGET_DELAY_MS, "Design review")
    }

    /** Resolve both tap positions before starting the slide, including the return to Chats. */
    private fun interruptSlide(
        device: UiDevice,
        firstId: String,
        lastId: String,
        delayMillis: Long,
        finalTitle: String,
    ) {
        /** The home chip has a dedicated accessibility tag. */
        fun center(folder: String): android.graphics.Point {
            val tag = if (folder == "home") CHAT_LIST_FILTER_CHIP_ALL_TAG else chatListFilterChipTag(folder)
            return checkNotNull(device.wait(Until.findObject(By.res(tag)), TIMEOUT_MS)).visibleCenter
        }
        val start = center(firstId)
        val end = center(lastId)
        assertTrue(device.click(start.x, start.y))
        SystemClock.sleep(delayMillis)
        assertTrue(device.click(end.x, end.y))
        assertNotNull(device.wait(Until.findObject(By.text(finalTitle)), TIMEOUT_MS))
        scenario.scenario.onActivity {
            val (first, last) = selections.takeLast(2)
            assertEquals(firstId, first.first)
            assertEquals(lastId, last.first)
            val interval = last.second - first.second
            assertTrue("The $lastId tap must interrupt the $firstId slide", interval < CHAT_FOLDER_TRANSITION_MILLIS)
        }
        SystemClock.sleep(HOLD_MS)
    }

    /** Tap a settled folder by its current accessibility bounds. */
    private fun tapFolder(
        device: UiDevice,
        testTag: String,
    ) {
        val chip = checkNotNull(device.wait(Until.findObject(By.res(testTag)), TIMEOUT_MS))
        chip.click()
    }

    /** Keep gesture, selection and draw markers on the UI thread after the initial mount marker. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountShowcase(mark: (String) -> Unit) {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Surface(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .semantics { testTagsAsResourceId = true }
                                .motionEventSpy { event -> recordFolderTouch(event, mark) },
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        ChatFolderSwitchShowcase(mark) { selections.add(it to SystemClock.uptimeMillis()) }
                    }
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val HOLD_MS = 550L
        const val REVERSAL_DELAY_MS = 125L
        const val RETARGET_DELAY_MS = 80L
    }
}

/** Observe app delivery without consuming the gesture. Event age uses the same uptime base as MotionEvent. */
private fun recordFolderTouch(
    event: MotionEvent,
    mark: (String) -> Unit,
) {
    val action =
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> "down"
            MotionEvent.ACTION_UP -> "up"
            MotionEvent.ACTION_CANCEL -> "cancel"
            else -> return
        }
    mark("${action}_${SystemClock.uptimeMillis() - event.eventTime}ms")
}

private data class DemoChatRow(
    val id: String,
    val title: String,
    val preview: String,
    val time: String,
    val badgeColor: Color,
    val unread: Int = 0,
)

/** Reports each folder selection as it retargets the transition between sample chat lists. */
@Composable
private fun ChatFolderSwitchShowcase(
    mark: (String) -> Unit,
    record: (String?) -> Unit,
) {
    val chips =
        remember {
            listOf(
                ChatFolderChipModel("home", SystemFolderKind.CHATS, "", 0, unfilteredHome = true),
                ChatFolderChipModel("groups", SystemFolderKind.GROUPS, "", 4),
                ChatFolderChipModel("work", null, "Work", 2),
                ChatFolderChipModel("unread", SystemFolderKind.UNREAD, "", 0),
                ChatFolderChipModel("archived", SystemFolderKind.ARCHIVED, "", 1),
            )
        }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    val destination = selectedFolderId
    val folderTransition = rememberChatFolderTransition("demo-account", destination, chips, allowed = true)
    val firstDraw =
        remember(destination, mark) {
            var pending = true
            Modifier.drawWithContent {
                drawContent()
                if (pending) {
                    pending = false
                    mark("draw_$destination")
                }
            }
        }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text(
            text = "Chats",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        ChatFolderPills(
            chips = chips,
            selectedFolderId = selectedFolderId,
            onSelect = {
                record(it)
                mark("select_$it")
                selectedFolderId = it
            },
            onEditFolder = {},
            onFolders = {},
            chatsUnreadCount = 6uL,
        )
        Box(Modifier.fillMaxSize().then(firstDraw).then(folderTransition)) {
            key(selectedFolderId) {
                DemoFolderListContent(selectedFolderId)
            }
        }
    }
}

@Composable
private fun DemoFolderListContent(folderId: String?) {
    val rows = remember(folderId) { demoRowsForFolder(folderId) }
    if (rows.isEmpty()) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("You're all caught up", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "No unread messages in this folder.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        items(rows, key = { it.id }) { row ->
            DemoChatListRow(row)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
        }
    }
}

@Composable
private fun DemoChatListRow(row: DemoChatRow) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(row.badgeColor),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                row.title.take(1),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(row.title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(
                    row.time,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                row.preview,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (row.unread > 0) {
            Box(
                Modifier.size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    row.unread.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
}

private fun demoRowsForFolder(folderId: String?): List<DemoChatRow> =
    when (folderId) {
        "groups" ->
            listOf(
                DemoChatRow("g1", "Core protocol", "MLS epoch rotation verified", "2m", Color(0xFF2B6CB0), 3),
                DemoChatRow("g2", "Mobile UI polish", "Folder switch 60fps capture ready", "14m", Color(0xFF2F855A), 1),
                DemoChatRow("g3", "Relay ops", "All regional relays healthy", "1h", Color(0xFF805AD5)),
                DemoChatRow("g4", "Release QA", "Pixel 6a smoke passed", "3h", Color(0xFFB7791F)),
            )
        "work" ->
            listOf(
                DemoChatRow("w1", "Release checklist", "Ready for sign-off before tag", "5m", Color(0xFFC53030), 2),
                DemoChatRow("w2", "Design review", "Shared-axis folder glide approved", "42m", Color(0xFF2C7A7B)),
                DemoChatRow("w3", "Infra alerts", "Zero dropped frames across batch", "2h", Color(0xFF4A5568)),
            )
        "unread" -> emptyList()
        "archived" ->
            listOf(
                DemoChatRow("a1", "2025 sprint archive", "Archived after v1 launch", "Oct 12", Color(0xFF718096)),
            )
        else ->
            listOf(
                DemoChatRow("c1", "Design sync", "Trying the new folder glide now!", "1m", Color(0xFF3182CE), 2),
                DemoChatRow("c2", "Alex Rivera", "Sent a photo from the test rig", "9m", Color(0xFF38A169), 1),
                DemoChatRow("c3", "Core protocol", "MLS epoch rotation verified", "18m", Color(0xFF2B6CB0), 3),
                DemoChatRow("c4", "Maya Chen", "Slash command & edit feel smooth", "1h", Color(0xFFD69E2E)),
                DemoChatRow("c5", "Release checklist", "Ready for sign-off before tag", "2h", Color(0xFFC53030)),
                DemoChatRow("c6", "Samira Patel", "See you at standup tomorrow", "Yesterday", Color(0xFF805AD5)),
            )
    }
