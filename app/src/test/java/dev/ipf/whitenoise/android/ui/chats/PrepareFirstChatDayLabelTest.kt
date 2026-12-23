package dev.ipf.whitenoise.android.ui.chats

import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** The day-label formatter is built once the list shows chats, away from the main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrepareFirstChatDayLabelTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** An empty list prepares nothing, and further chats do not repeat the work. */
    @Test
    fun preparesOnceInTheBackgroundAfterChatsShow() {
        val threads = CopyOnWriteArrayList<Thread>()
        val chats = mutableIntStateOf(0)
        composeRule.setContent {
            val listState = rememberLazyListState()
            LazyColumn(Modifier.size(100.dp), listState) { items(chats.intValue) { Text("Chat $it") } }
            LaunchedEffect(listState) { prepareFirstChatDayLabel(listState) { threads += Thread.currentThread() } }
        }
        composeRule.waitForIdle()
        assertEquals("Nothing runs before the list has chats", 0, threads.size)

        repeat(2) {
            composeRule.runOnUiThread {
                chats.intValue++
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            composeRule.waitUntil { threads.isNotEmpty() }
            composeRule.waitForIdle()
        }
        assertEquals(1, threads.size)
        assertNotSame(Looper.getMainLooper().thread, threads.single())
    }
}
