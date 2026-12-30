package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Reproduces Compose cancelling an old preparation scope before starting the replacement recipient effect. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class DmPreparationEffectOwnershipTest {
    @get:Rule val composeRule = createComposeRule()

    /** A revision replaces the lookup effect; dismissal cancels the pending prewarm on its original attempt. */
    @Test fun chatRevisionRetainsPrewarmUntilPickerDisposal() {
        val records = mutableListOf<Map<String, Any>>()
        val interaction = DmCreationInteraction(records::add)
        val session = NewMessageSession { true }
        val key = NewMessageRecipientPreparationKey("a", 1, "q", "p")
        val revision = mutableStateOf(0L)
        val mounted = mutableStateOf(true)
        val heldPrewarm = CompletableDeferred<Unit>()
        composeRule.setContent {
            if (mounted.value) {
                val coordinator = rememberRecipientPreparation(session)
                DisposableEffect(coordinator) { onDispose { coordinator.clear() } }
                val capturedKey = key.copy(chatRevision = revision.value)
                LaunchedEffect(capturedKey) {
                    coordinator
                        .prepare(
                            this,
                            capturedKey,
                            prewarm = { heldPrewarm.await() },
                            lookup = { NewMessageDirectChatResolution(null, true) },
                            diagnosticAttempt = interaction.preparation(),
                        ).awaitCompletion()
                }
            }
        }
        composeRule.runOnIdle {
            assertEquals(2, records.count { it["attempt"] == 0L && it["outcome"] == "start" })
            revision.value++
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            assertEquals(listOf(0L), records.filter { it["phase"] == "prewarm" }.map { it["attempt"] })
            assertEquals(2, records.count { it["phase"] == "existing_lookup" && it["outcome"] == "success" })
            assertTrue(records.none { it["phase"] == "owner" || it["outcome"] == "cancelled" })
            mounted.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            assertEquals(listOf(0L), records.filter { it["phase"] == "owner" }.map { it["attempt"] })
            assertEquals(listOf(0L), records.filter { it["outcome"] == "cancelled" }.map { it["attempt"] })
        }
    }

    /** Key replacement records the old unfinished ordinal even when its Deferreds are already cancelled. */
    @Test fun composeScopeCancellationBeforeReplacementKeepsOwnerAttribution() {
        val records = mutableListOf<Map<String, Any>>()
        val interaction = DmCreationInteraction(records::add)
        val session = NewMessageSession { true }
        val key = mutableStateOf(NewMessageRecipientPreparationKey("a", 1, "q", "p"))
        val mounted = mutableStateOf(true)
        var disposed = false
        val heldPrewarm = CompletableDeferred<Unit>()
        val heldLookup = CompletableDeferred<NewMessageDirectChatResolution>()
        composeRule.setContent {
            if (mounted.value) {
                val coordinator = rememberRecipientPreparation(session)
                DisposableEffect(Unit) {
                    onDispose {
                        coordinator.clear()
                        disposed = true
                    }
                }
                val capturedKey = key.value
                LaunchedEffect(capturedKey) {
                    coordinator
                        .prepare(
                            this,
                            capturedKey,
                            prewarm = { if (capturedKey.runtimeGeneration == 1) heldPrewarm.await() },
                            lookup = {
                                if (capturedKey.runtimeGeneration == 1) {
                                    heldLookup.await()
                                } else {
                                    NewMessageDirectChatResolution(null, true)
                                }
                            },
                            diagnosticAttempt = interaction.preparation(),
                        ).awaitCompletion()
                }
            }
        }
        composeRule.runOnIdle {
            assertEquals(2, records.count { it["attempt"] == 0L && it["outcome"] == "start" })
            key.value = key.value.copy(runtimeGeneration = 2)
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            val ownerRecords = records.filter { it["phase"] == "owner" }
            assertEquals(1, ownerRecords.size)
            assertEquals(0L, ownerRecords.single()["attempt"])
            assertEquals("owner_replaced", ownerRecords.single()["failure"])
            assertEquals(2, records.count { it["attempt"] == 0L && it["outcome"] == "cancelled" })
            assertTrue(records.any { it["attempt"] == 1L && it["outcome"] == "success" })
            mounted.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            assertTrue(disposed)
            assertEquals(1, records.count { it["phase"] == "owner" })
        }
    }
}
