package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.appModuleSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The throwaway chat of a diagnostics ping is archived on every exit. */
@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticPingTest {
    private val steps = mutableListOf<String>()

    /** A ping that succeeds archives its chat and returns the id. */
    @Test fun aSentPingArchivesItsChat() =
        runTest {
            assertEquals(CHAT, ping())
            assertEquals(ALL_STEPS, steps)
        }

    /** A failed send still archives the chat, and the send's own failure reaches the log. */
    @Test fun aFailedSendStillArchivesAndIsReported() =
        runTest {
            val failure =
                runCatching {
                    ping(send = { error("relay refused") }, archive = { error("archive failed") })
                }.exceptionOrNull()
            assertEquals("relay refused", failure?.message)
            assertEquals(ALL_STEPS, steps)
        }

    /** Closing the screen while the ping is being sent still archives the chat. */
    @Test fun closingTheScreenDuringTheSendStillArchives() =
        runTest {
            val held = CompletableDeferred<Unit>()
            closeWhileHeld(held, expectedSoFar = ALL_STEPS.take(2)) { ping(send = { held.await() }) }
        }

    /** Closing the screen while the chat is being created still archives it once it exists. */
    @Test fun closingTheScreenDuringTheCreationStillArchives() =
        runTest {
            val held = CompletableDeferred<Unit>()
            closeWhileHeld(held, expectedSoFar = ALL_STEPS.take(1)) { ping(create = { held.await() }) }
        }

    /** The Diagnostics screen creates, sends and archives only through the helper the other tests run. */
    @Test fun theScreenPingsOnlyThroughTheHelper() {
        val screen = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/DiagnosticsScreen.kt")
        val parts = screen.split("pingThroughThrowawayChat(")
        assertEquals("the screen calls the helper once", 2, parts.size)
        val ping = parts.last().substringBefore("appendLog(")
        listOf("createGroup(", "sendText(", "setGroupArchived(").forEach { call ->
            assertTrue("$call is handed to the helper", call in ping)
            assertEquals("$call is not used elsewhere", 2, screen.split(call).size)
        }
    }

    /** Cancels [block] while a step waits for [held], then lets that step end. */
    private suspend fun TestScope.closeWhileHeld(
        held: CompletableDeferred<Unit>,
        expectedSoFar: List<String>,
        block: suspend () -> Unit,
    ) {
        val screen: Job = launch { block() }
        runCurrent()
        assertEquals(expectedSoFar, steps)
        screen.cancel()
        held.complete(Unit)
        screen.join()
        assertTrue(screen.isCancelled)
        assertEquals(ALL_STEPS, steps)
    }

    /** Runs the production sequence, recording each step before its fake outcome. */
    private suspend fun ping(
        create: suspend () -> Unit = {},
        send: suspend () -> Unit = {},
        archive: suspend () -> Unit = {},
    ): String =
        pingThroughThrowawayChat(
            create = {
                steps += "create"
                create()
                CHAT
            },
            send = { chat ->
                steps += "send $chat"
                send()
            },
            archive = { chat ->
                steps += "archive $chat"
                archive()
            },
        )

    private companion object {
        const val CHAT = "chat"
        val ALL_STEPS = listOf("create", "send $CHAT", "archive $CHAT")
    }
}
