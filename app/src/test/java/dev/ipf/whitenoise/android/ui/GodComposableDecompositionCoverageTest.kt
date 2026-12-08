package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GodComposableDecompositionCoverageTest {
    @Test
    fun conversationMediaWorkLivesOutsideConversationScreenComposition() {
        val screenSource = source("conversation/ConversationScreen.kt").motionOwnerSource()
        val sender =
            source("conversation/ConversationMediaSender.kt").motionOwnerSource() +
                source("conversation/ConversationAttachmentReader.kt").motionOwnerSource()

        assertTrue(
            "ConversationScreen must remember one media sender holder",
            "rememberConversationMediaSender(" in screenSource,
        )
        listOf(
            "sendSharedContact",
            "sendVoiceAttachment",
            "readImageAttachment",
            "readPickedDocuments",
            "readPickedImages",
            "sendStagedAttachments",
        ).forEach { helper ->
            assertFalse("$helper must not remain in ConversationScreen", "fun $helper(" in screenSource)
            assertTrue("ConversationMediaSender module must own $helper", "fun $helper(" in sender)
        }
        assertFalse(
            "the unused legacy sendPickedMedia path should be deleted",
            "fun sendPickedMedia(" in screenSource || "fun sendPickedMedia(" in sender,
        )
    }

    @Test
    fun conversationUiTreeLivesInNamedRestartScopes() {
        val screenSource = source("conversation/ConversationScreen.kt").motionOwnerSource()
        val screenBody = screenSource.functionBody("ConversationScreen")

        // The scaffold's bars render through slot composables, each of which delegates to its component.
        val barSlots =
            mapOf(
                "ConversationTopBar" to "ConversationTopBarSlot",
                "ConversationBottomBar" to "ConversationBottomBarSlot",
            )
        // The transcript's rows render through a chain of named composables, each of which delegates to the next.
        val transcriptChain =
            listOf(
                "ConversationTranscriptContent",
                "ConversationTranscriptBody",
                "ConversationMessageList",
                "ConversationTimelineListRow",
                "ConversationTimelineItem",
                "TimelineRow",
            )
        val componentFiles =
            mapOf(
                "ConversationTopBar" to "conversation/ConversationTopBar.kt",
                "ConversationBottomBar" to "conversation/ConversationBottomBar.kt",
                "TimelineRow" to "conversation/TimelineRow.kt",
            )
        componentFiles.forEach { (component, path) ->
            val slot = barSlots[component]
            if (component == transcriptChain.last()) {
                val entry = transcriptChain.first()
                assertTrue("ConversationScreen must delegate to $entry", "$entry(" in screenBody)
                transcriptChain.zipWithNext().forEach { (owner, next) ->
                    assertTrue("$owner must delegate to $next", "$next(" in screenSource.functionBody(owner))
                }
            } else if (slot == null) {
                assertTrue("ConversationScreen must delegate to $component", "$component(" in screenBody)
            } else {
                assertTrue("ConversationScreen must delegate to $slot", "$slot(" in screenBody)
                val slotBody = source("conversation/$slot.kt").motionOwnerSource().functionBody(slot)
                assertTrue("$slot must delegate to $component", "$component(" in slotBody)
            }
            assertTrue(
                "$component must be a named composable restart scope",
                source(path).motionOwnerSource().contains("internal fun $component("),
            )
        }
        assertFalse("ConversationScreen must not own TopAppBar rendering", "TopAppBar(" in screenSource)
        assertFalse("ConversationScreen must not own composer rendering", "ComposerBar(" in screenSource)
        assertFalse("ConversationScreen must not own message bubble rendering", "MessageBubble(" in screenSource)
    }

    @Test
    fun messageBubbleMediaPartitioningLivesInRememberedHolder() {
        val bubbleBody =
            source("conversation/messages/MessageBubble.kt")
                .motionOwnerSource()
                .functionBody("MessageBubble")
        val mediaHolder = source("conversation/messages/BubbleMedia.kt").motionOwnerSource()

        assertTrue("MessageBubble must use the extracted media holder", "rememberBubbleMedia(" in bubbleBody)
        assertTrue("The extracted holder must be immutable", "@Immutable" in mediaHolder)
        val partitioningResultNames =
            listOf("val indexedMedia =", "val images =", "val audio =", "val videos =", "val files =")
        assertFalse(
            "MessageBubble must not own media partitioning result lists",
            partitioningResultNames.any(bubbleBody::contains),
        )
    }

    /**
     * A queued Select text keeps the holder it was built with. When a pending send confirms, the record id replaces
     * the text layouts and so the holder; the old holder must keep its own inputs, never the confirmed message's.
     */
    @Test
    fun messageBubbleTextSelectionKeepsInputsPerHolder() {
        val bubbleBody =
            source("conversation/messages/MessageBubble.kt").readText().functionBody("MessageBubble")
        val remembered =
            source("conversation/messages/MessageBubbleTextSelection.kt")
                .readText()
                .functionBody("rememberMessageBubbleTextSelection")

        assertTrue(
            "MessageBubble must use the text selection holder",
            "rememberMessageBubbleTextSelection(" in bubbleBody,
        )
        assertTrue(
            "inputs must be remembered on the holder's key, never shared across holders",
            remembered.contains("remember(textLayouts) { mutableStateOf(inputs) }") &&
                remembered.contains("latest.value = inputs") &&
                remembered.contains("remember(textLayouts) {\n        MessageBubbleTextSelection(") &&
                !remembered.contains("rememberUpdatedState"),
        )
    }

    @Test
    fun messageBubbleUiBlocksLiveInNamedRestartScopes() {
        val bubbleSource = source("conversation/messages/MessageBubble.kt").motionOwnerSource()
        val bubbleBody = bubbleSource.functionBody("MessageBubble")
        val componentsSource = source("conversation/messages/BubbleContentBlocks.kt").motionOwnerSource()

        listOf("BubbleMediaBlocks", "BubbleBodyFooterAndRetry").forEach { component ->
            assertTrue("MessageBubble must delegate to $component", "$component(" in bubbleBody)
            assertTrue(
                "$component must be a named composable restart scope",
                componentsSource.contains("internal fun $component(") ||
                    componentsSource.contains("internal fun ColumnScope.$component("),
            )
        }
        assertFalse("media UI must not remain an inline composable lambda", "val mediaBlocks:" in bubbleBody)
        assertFalse(
            "body/footer UI must not remain an inline composable lambda",
            "val bodyFooterAndRetry:" in bubbleBody,
        )
    }

    /**
     * A menu action queued behind the exit animation keeps the holder it was built with. When a pending send
     * confirms, the record id replaces the poll owner and so the holder; the old holder must keep its own inputs,
     * never the confirmed message's.
     */
    @Test
    fun messageBubbleActionsKeepInputsPerHolder() {
        val bubbleBody =
            source("conversation/messages/MessageBubble.kt").readText().functionBody("MessageBubble")
        val remembered =
            source("conversation/messages/MessageBubbleActions.kt")
                .readText()
                .functionBody("rememberMessageBubbleActions")
        val keys = "remember(appState, controller, surfaces, pollOwner)"

        assertTrue("MessageBubble must use the actions holder", "rememberMessageBubbleActions(" in bubbleBody)
        assertTrue(
            "inputs must be remembered on the holder's keys, never shared across holders",
            remembered.contains("$keys { mutableStateOf(inputs) }") &&
                remembered.contains("latest.value = inputs") &&
                remembered.contains("$keys {\n        MessageBubbleActions(") &&
                !remembered.contains("rememberUpdatedState"),
        )
    }

    private fun source(relativePath: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/$relativePath"),
        ).firstOrNull { it.exists() }
            ?: error("Missing source file: $relativePath")
}
