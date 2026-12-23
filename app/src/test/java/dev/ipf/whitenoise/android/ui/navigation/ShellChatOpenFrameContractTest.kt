package dev.ipf.whitenoise.android.ui.navigation

import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.translation.IncomingLanguageDetector
import dev.ipf.whitenoise.android.ui.composableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Opening a chat builds the conversation in one frame, so the unchanged chat list screen, its bars and its row
 * composables must not run again in it. A small part inside a row that reads its own state may still run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ShellChatOpenFrameContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)

    /** The open tests look for list parts by name, so a renamed one must fail here instead of never being found. */
    @Test fun theListComposesUnderTheNamesTheOpenTestsLookFor() {
        val runs = composableRuns { shell.withMountedShell(mutableStateOf(360.dp), messageFixture()) { _, _ -> } }
        assertEquals(LIST_PARTS, LIST_PARTS.intersect(runs.toSet()))
    }

    /** The list builds the platform's day-label formatter in the background, so opening a chat finds it ready. */
    @Test
    fun openingAChatDoesNotBuildTheDayLabelFormatter() {
        val formatters = platformDayLabelFormatters()
        formatters.evictAll()
        shell.withMountedShell(mutableStateOf(360.dp), messageFixture()) { fixture, _ ->
            shell.awaitCondition { formatters.size() > 0 }
            val built = formatters.putCount()
            val frames = openingFrames(fixture.target.groupIdHex)
            assertTrue("The first frame builds the conversation", CONVERSATION in frames.first())
            assertEquals(built, formatters.putCount())
        }
    }

    /** The first open and a repeat open compose the conversation without the list screen, its bars or a whole row. */
    @Test fun openingAChatDoesNotComposeTheListAgain() {
        shell.withMountedShell(mutableStateOf(360.dp), messageFixture()) { fixture, holder ->
            repeat(2) { open ->
                val frames = openingFrames(fixture.target.groupIdHex)
                assertTrue("The first frame of open $open builds the conversation", CONVERSATION in frames.first())
                frames.forEachIndexed { frame, runs ->
                    val listRuns = runs.filter { it in LIST_PARTS }.groupingBy { it }.eachCount()
                    assertEquals("List work in frame $frame of open $open", emptyMap<String, Int>(), listRuns)
                }
                assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
                Espresso.pressBack()
                shell.awaitCondition { holder.selectedChat.value == null }
                shell.settle()
                composeRule.onNodeWithTag(rowTag(fixture.target.groupIdHex)).assertIsDisplayed()
            }
        }
    }

    /** A closed translation feature must not compile its language patterns while the first chat is appearing. */
    @Test
    fun openingAChatDoesNotBuildTheLanguageDetector() {
        val shared = IncomingLanguageDetector::class.java.getDeclaredField("sharedDetector")
        shared.isAccessible = true
        shell.withMountedShell(mutableStateOf(360.dp), messageFixture()) { fixture, _ ->
            shared.set(null, null)
            val frames = openingFrames(fixture.target.groupIdHex)
            assertTrue("The first frame builds the conversation", CONVERSATION in frames.first())
            assertNull(shared.get(null))
        }
    }

    /** Member details load in the background after the list appears, often while the first chat is being tapped. */
    @Test
    fun membersLoadingWithoutARowChangeDoesNotComposeTheListAgain() {
        shell.withMountedShell(mutableStateOf(360.dp), messageFixture()) { fixture, _ ->
            val controller = requireNotNull(fixture.appState.chatsController)
            val runs =
                composableRuns {
                    composeRule.runOnIdle { controller.memberSnapshotsRevision += 1L }
                    composeRule.waitForIdle()
                }
            assertEquals(emptyList<String>(), runs.filter { it in LIST_PARTS })
        }
    }

    /** Beside the list, each open hands over from the chat on screen, not from the one open when the list composed. */
    @Config(qualifiers = "en-w1280dp-h800dp-mdpi")
    @Test
    fun openingAnotherChatBesideTheListReplacesTheOpenOne() {
        val fixture = messageFixture(distinctGroupsPerRow = true)
        val groups = fixture.rows.map { it.groupIdHex }
        val attached = {
            val controllers = fixture.appState.attachedConversationControllers()
            controllers.mapTo(mutableSetOf()) { it.group.groupIdHex }
        }
        shell.withMountedShell(mutableStateOf(EXPANDED_WIDTH), fixture) { _, holder ->
            repeat(3) { row ->
                val handingOver = groups.subList(maxOf(row - 1, 0), row + 1).toSet()
                openingFrames(groups[row]) {
                    assertEquals("The replaced chat keeps its controller for the hand-off", handingOver, attached())
                }
                shell.awaitCondition { reads(message(row)) }
                assertEquals(groups[row], holder.selectedChat.value?.id)
                assertEquals(groups[row], fixture.appState.activeConversationGroupIdHex)
                if (row > 0) assertFalse("Chat ${row - 1} left the screen", reads(message(row - 1)))
                assertEquals("Only the open chat keeps a controller", setOf(groups[row]), attached())
            }
        }
    }

    /** The diagnostics prompt sits in the list, which no longer composes with an open, yet it still follows it. */
    @Config(qualifiers = "en-w1280dp-h800dp-mdpi")
    @Test
    fun theDiagnosticsPromptHidesWhileAChatIsOpen() {
        val mounted = messageFixture()
        shell.withMountedShell(
            width = mutableStateOf(EXPANDED_WIDTH),
            fixture = mounted,
            shell = { holder ->
                MainShell(appState = mounted.appState, stateHolder = holder, diagnosticsPrompt = { Text(PROMPT) })
            },
        ) { fixture, holder ->
            assertTrue(reads(PROMPT))
            repeat(2) {
                shell.openTarget(fixture, holder)
                assertTrue(composeRule.onAllNodesWithTag(TWO_PANE_LIST_TAG).fetchSemanticsNodes().isNotEmpty())
                assertFalse("The prompt hides beside an open chat", reads(PROMPT))
                composeRule.runOnUiThread { holder.dispatchShellNav(ShellNavEvent.CloseConversation) }
                shell.awaitCondition { holder.selectedChat.value == null }
                shell.settle()
                assertTrue("The prompt returns with the list", reads(PROMPT))
            }
        }
    }

    /**
     * Taps the row and returns what each of the first frames composed, then lets the open finish. [afterFirstFrame]
     * runs while the conversation is still arriving.
     */
    private fun openingFrames(
        groupId: String,
        afterFirstFrame: () -> Unit = {},
    ): List<List<String>> {
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag(rowTag(groupId)).performClick()
        val frames =
            List(OPENING_FRAMES) { frame ->
                val runs =
                    composableRuns {
                        composeRule.runOnUiThread { Snapshot.sendApplyNotifications() }
                        composeRule.mainClock.advanceTimeByFrame()
                    }
                if (frame == 0) afterFirstFrame()
                runs
            }
        composeRule.mainClock.autoAdvance = true
        shell.settle()
        return frames
    }

    /** The cache Android fills when it first formats a relative day such as "Today". */
    private fun platformDayLabelFormatters(): LruCache<*, *> {
        val field = Class.forName("android.text.format.RelativeDateTimeFormatter").getDeclaredField("CACHED_FORMATTERS")
        field.isAccessible = true
        return field.get(null) as LruCache<*, *>
    }

    private fun rowTag(groupId: String) = "chat.row.$groupId"

    /** True while any composed node, merged or not, carries [text]. */
    private fun reads(text: String): Boolean {
        val carriers = composeRule.onAllNodes(hasText(text, substring = true), useUnmergedTree = true)
        return carriers.fetchSemanticsNodes().isNotEmpty()
    }

    /** The one message of the nth chat this test opens. */
    private fun message(open: Int) = "chat open frame message $open"

    /** Rows that each have their own group are opened in list order; otherwise every open is the last row's chat. */
    private fun messageFixture(distinctGroupsPerRow: Boolean = false): ReturnFixture {
        val groups = ReturnFixture().rows.map { it.groupIdHex }
        val scripts =
            List(OPEN_SCRIPTS) { open ->
                val groupId = if (distinctGroupsPerRow) groups[open] else groups.last()
                val record = timelineRecord("a$open".repeat(32), 1uL)
                val page = timelinePage(record.copy(groupIdHex = groupId, plaintext = message(open)))
                ScriptedConversationTimelineSubscription(page)
            }
        return ReturnFixture(timelineScripts = scripts, distinctGroupsPerRow = distinctGroupsPerRow)
    }

    private companion object {
        val EXPANDED_WIDTH = 661.dp
        const val OPEN_SCRIPTS = 4
        const val OPENING_FRAMES = 5
        const val PROMPT = "chat open frame prompt"
        const val CONVERSATION = "ConversationScreen"

        /** The list route, its bars and its rows. */
        val LIST_PARTS =
            setOf("ChatsScreen", "ChatsTopBarSlot", "ChatsBottomBarSlot", "ChatRow", "ChatListRowContent")
    }
}
