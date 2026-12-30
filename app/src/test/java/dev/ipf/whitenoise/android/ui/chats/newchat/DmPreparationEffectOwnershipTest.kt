package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MemberKeyPackagePrewarmSummaryFfi
import dev.ipf.whitenoise.android.core.TestNip19
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy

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
        val heldLookup = CompletableDeferred<NewMessageDirectChatResolution>()
        composeRule.setContent {
            if (mounted.value) {
                val capturedKey = key.copy(chatRevision = revision.value)
                val coordinator = rememberRecipientPreparation(session, capturedKey)
                LaunchedEffect(capturedKey) {
                    coordinator
                        .prepare(
                            this,
                            capturedKey,
                            prewarm = { heldPrewarm.await() },
                            lookup = {
                                if (capturedKey.chatRevision == 0L) {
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
            revision.value++
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            assertEquals(listOf(0L), records.filter { it["phase"] == "prewarm" }.map { it["attempt"] })
            assertEquals(1, records.count { it["phase"] == "existing_lookup" && it["outcome"] == "success" })
            val cancelled = records.single { it["outcome"] == "cancelled" }
            assertEquals("existing_lookup", cancelled["phase"])
            assertEquals(0L, cancelled["attempt"])
            assertTrue(records.none { it["phase"] == "owner" })
            mounted.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.runOnIdle {
            assertEquals(listOf(0L), records.filter { it["phase"] == "owner" }.map { it["attempt"] })
            val cancelled = records.filter { it["outcome"] == "cancelled" }
            assertEquals(listOf("existing_lookup", "prewarm"), cancelled.map { it["phase"] })
            assertEquals(listOf(0L, 0L), cancelled.map { it["attempt"] })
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
                val capturedKey = key.value
                val coordinator = rememberRecipientPreparation(session, capturedKey)
                DisposableEffect(Unit) { onDispose { disposed = true } }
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

    /** A query edit while IO is queued must fence the original native call, even before disposal. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun queuedNativePrewarmRechecksQueryAfterDispatch() =
        runTest {
            val native = RecipientPrewarmNative()
            val state = recipientPrewarmAppState(native, StandardTestDispatcher(testScheduler))
            var query = "first query"
            val queued =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.prewarmNewMessageRecipient(ACCOUNT_REF, ACCOUNT_HEX) { query == "first query" }
                }
            try {
                assertTrue(queued.isActive)
                query = "replacement query"
                runCurrent()
                assertTrue(queued.isCancelled)
                assertTrue(native.references.isEmpty())
            } finally {
                queued.cancel()
                state.runtimeMirrors.blocks.stop()
                state.mutationsScope.cancel()
            }
        }

    /** The real picker retains its pending prewarm when the displayed native reference changes to an npub. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resolvedRecipientRetainsPendingPrewarmWhenDisplayNpubWarms() {
        val native = RecipientPrewarmNative()
        val io = StandardTestDispatcher()
        val targetNpub = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
        val targetHex = requireNotNull(TestNip19.npubToHex(targetNpub))
        val displayNpub = CompletableDeferred<String>()
        val state = recipientPrewarmAppState(native, io) { id -> if (id == targetHex) displayNpub.await() else null }
        val mounted = mutableStateOf(true)
        try {
            composeRule.setUiOtherContent {
                if (mounted.value) NewMessageScreen(state, {}, {}, { _, _ -> })
            }
            composeRule.onNodeWithTag("new_message.searchField").performTextReplacement(targetNpub)
            composeRule.waitUntil(timeoutMillis = 5_000) {
                io.scheduler.runCurrent()
                native.references.isNotEmpty()
            }
            assertEquals(listOf(targetHex), native.references)
            val initialRevision = state.profileAccountRevisionForCompose(targetHex)
            displayNpub.complete(targetNpub)
            composeRule.waitUntil(timeoutMillis = 5_000) {
                io.scheduler.runCurrent()
                state.profileAccountRevisionForCompose(targetHex) != initialRevision &&
                    state.npubForDisplay(targetHex) == targetNpub
            }
            composeRule.runOnIdle { io.scheduler.runCurrent() }
            assertEquals("Warming the display npub restarted prewarm", listOf(targetHex), native.references)
            assertEquals("Warming the display npub ended the original prewarm", 0, native.completed)
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.runOnIdle { io.scheduler.runCurrent() }
            native.release.complete(Unit)
            state.runtimeMirrors.blocks.stop()
            state.profileScope.cancel()
            state.mutationsScope.cancel()
        }
    }

    /** Uses the generated binding shape with a suspendable test double and no native runtime. */
    private fun recipientPrewarmAppState(
        native: RecipientPrewarmNative,
        io: CoroutineDispatcher,
        displayNpub: suspend (String) -> String? = { null },
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { TestNip19.npubToHex(it) },
            accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
            profileRefreshRequest = {},
            npubPresentationReader = displayNpub,
            initialMarmotRuntime = AppMarmotRuntime("recipient-prewarm-test", native.engine),
            marmotIoDispatcher = io,
        ).also { it.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), ACCOUNT_REF) }

    private class RecipientPrewarmNative {
        val references = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        var completed = 0
            private set

        val engine: MarmotInterface =
            object : MarmotInterface by unavailable() {
                override suspend fun prewarmGroupMemberKeyPackages(
                    accountRef: String,
                    memberRefs: List<String>,
                ): MemberKeyPackagePrewarmSummaryFfi {
                    references += memberRefs
                    try {
                        release.await()
                        return MemberKeyPackagePrewarmSummaryFfi(1uL, 1uL, 0uL, 0uL)
                    } finally {
                        completed++
                    }
                }
            }

        private fun unavailable(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                error("Unexpected native call in recipient prewarm fixture: ${method.name}")
            } as MarmotInterface
    }
}
