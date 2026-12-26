package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.ui.account.otherAccountAvatarTag
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * One bounded sample using real local accounts, native projections and the mounted shortcut.
 *
 * It keeps a timed message schedule, so it runs only with `-e shortcutSwitchMeasurement true`, and the full device
 * suite leaves it out.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ShortcutAccountSwitchMeasurementDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var mounted by mutableStateOf(false)

    @Test
    fun measuresPopulatedShortcutSwitchAndForegroundRefill() =
        runBlocking {
            assumeTrue(InstrumentationRegistry.getArguments().getString("shortcutSwitchMeasurement") == "true")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = File(context.cacheDir, "shortcut-measure-${UUID.randomUUID()}")
            check(root.mkdir())
            try {
                LoopbackNostrRelay(advertisedMaxLimit = 300).use { relay ->
                    val relays = listOf(relay.url)
                    val chat = withTimeout(60_000L) { seed(root, relays) }
                    val native = openRuntime(root, relays)
                    try {
                        exercise(context, root, native, chat)
                    } finally {
                        withContext(NonCancellable) { cleanupStep("native shutdown") { native.shutdownAndClose() } }
                    }
                }
            } finally {
                context.deleteSharedPreferences(root.name)
                check(root.deleteRecursively())
            }
        }

    /** Creates two accounts, 64 target-owned chats and one accepted shared chat. */
    private suspend fun seed(
        root: File,
        relays: List<String>,
    ): FixtureChat {
        val native = openRuntime(root, relays)
        try {
            native.start()
            val active = native.createIdentity(relays, relays)
            val inactive = native.createIdentity(relays, relays)
            native.createGroup(active.label, SOURCE, emptyList(), null).requireCreatedGroupId()
            val invitees = listOf(inactive.accountIdHex)
            val group = native.createGroup(active.label, SHARED, invitees, null).requireCreatedGroupId()
            awaitStage("pending invitation") { native.chatListRow(inactive.label, group)?.pendingConfirmation == true }
            acceptInvite(native, inactive.label, group)
            repeat(FILLER_ROWS) { index ->
                val name = "Fixture row $index"
                val row = native.createGroup(inactive.label, name, emptyList(), null).requireCreatedGroupId()
                if (index < ARCHIVED_ROWS) native.setGroupArchived(inactive.label, row, true)
            }
            native.sendText(active.label, group, "Fixture baseline")
            awaitStage("accepted fixture preview") {
                native.chatListRow(inactive.label, group)?.lastMessage?.plaintext == "Fixture baseline"
            }
            return FixtureChat(active, inactive, group)
        } finally {
            withContext(NonCancellable) { withTimeout(15_000L) { native.shutdownAndClose() } }
        }
    }

    /** Accepts the shared chat, retrying only while the account worker is busy. */
    private suspend fun acceptInvite(
        native: Marmot,
        account: String,
        group: String,
    ) {
        repeat(10) { attempt ->
            try {
                native.acceptGroupInvite(account, group)
                return
            } catch (busy: MarmotKitException.AccountWorkerBusy) {
                // Inherited fixture retries this definite pre-admission refusal only.
                if (attempt == 9) throw busy
                delay(100L)
            }
        }
    }

    /** Runs the three samples against one app state on the seeded store. */
    private suspend fun exercise(
        context: Context,
        root: File,
        native: Marmot,
        chat: FixtureChat,
    ) = coroutineScope {
        val target = chat.inactive.label
        val runtime = RuntimeProbe(native, target)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { label -> chat.accounts.firstOrNull { it.label == label }?.accountIdHex },
                accounts = chat.accounts,
                activeAccountRef = chat.active.label,
                marmotRuntimeFactory = { AppMarmotRuntime(root.absolutePath, runtime) },
                schedulePushWakeRecovery = { false },
                preferences = context.getSharedPreferences(root.name, Context.MODE_PRIVATE),
            )
        runtime.targetIsActive = { app.activeAccountRef == target }
        val watchers = mutableListOf<Job>()
        try {
            withTimeout(30_000L) { app.bootstrap() }
            withContext(Dispatchers.Main.immediate) {
                assertEquals(AppPhase.Ready, app.phase)
                app.setAppInForeground(false)
                app.updateQuickAccountSwitching(true)
                assertEquals(listOf(target), app.quickSwitchAvatarAccounts().map { it.label })
            }
            check(PerformanceDiagnostics.start().active)
            val watch = RefillWatch(app, runtime, target)
            watchers += launch(Dispatchers.Default) { watch.followCache() }
            watchers += launch(Dispatchers.IO) { watch.followEvents(native) }
            metric("catchup") {
                val immediate = measureForeground(app, runtime, holdMs = 0L)
                // Use the real cooldown with the same account and runtime on both sides.
                delay(ForegroundCatchUpPolicy.BRIEF_SWITCH_COOLDOWN_MILLIS + 500L)
                val held = measureForeground(app, runtime, holdMs = HOLD_MS)
                "immediate=$immediate held=$held"
            }
            metric("settle") { watch.awaitSettled() }
            metric("traffic") {
                val all = native.presentedChatList(target, includeArchived = true).rows.size
                val unarchived = native.presentedChatList(target, includeArchived = false).rows.size
                assertEquals(FILLER_ROWS + 1, all)
                assertEquals(FILLER_ROWS + 1 - ARCHIVED_ROWS, unarchived)
                measureTraffic(app, runtime, native, chat, watch)
            }
            metric("settle_after_traffic") { watch.awaitSettled() }
            metric("switch") { measureSwitch(app, runtime, chat) }
        } finally {
            release(app, watchers)
        }
    }

    /** Runs one cleanup [step], logs how long it took and names it, with [details], when it does not finish. */
    private suspend fun cleanupStep(
        name: String,
        details: () -> String = { "" },
        step: suspend () -> Unit,
    ) {
        val began = SystemClock.elapsedRealtime()
        val finished = withTimeoutOrNull(15_000L) { step() } != null
        val waited = SystemClock.elapsedRealtime() - began
        Log.i("WN5933", "cleanup=$name finished=$finished waited_ms=$waited ${if (finished) "" else details()}")
        check(finished) { "Cleanup did not finish: $name" }
    }

    /** Unmounts the shell and stops everything the sample started. */
    private suspend fun release(
        app: WhiteNoiseAppState,
        watchers: List<Job>,
    ) {
        withContext(NonCancellable) {
            withTimeout(5_000L) { watchers.forEach { it.cancelAndJoin() } }
            try {
                if (mounted) {
                    compose.runOnIdle { mounted = false }
                    compose.waitForIdle()
                }
            } finally {
                PerformanceDiagnostics.stop()
                withContext(Dispatchers.Main.immediate) {
                    app.setAppInForeground(false)
                    app.accountSetup.close()
                }
                cleanupStep("listeners") { app.runtimeListenerTeardownOwner.stopForAccountTeardown() }
                // The connection service reports to the installed app, never to this app state. The delivery change
                // that waits for that report holds the lock the last switch needs to finish, so it is stopped first.
                val delivery = app.notificationScope.coroutineContext[Job]
                cleanupStep("notification jobs", { "${delivery?.children?.toList()}" }) { delivery?.cancelAndJoin() }
                val mutations = app.mutationsScope.coroutineContext[Job]
                cleanupStep("app jobs", { "${mutations?.children?.toList()}" }) { mutations?.cancelAndJoin() }
            }
        }
    }

    /** Times one shortcut tap with a prepared list and one without. */
    private fun measureSwitch(
        app: WhiteNoiseAppState,
        runtime: RuntimeProbe,
        chat: FixtureChat,
    ): String {
        val target = chat.inactive.label
        compose.setContent { if (mounted) WhiteNoiseTheme { MainShell(appState = app) } }
        compose.runOnIdle { mounted = true }
        awaitDisplayed(SOURCE)
        val warm = tapAndMeasure(app, runtime, target, expectedReads = 0)
        val returnCursor = PerformanceDiagnostics.exportLines().size
        tapAccount(chat.active.label)
        awaitDisplayed(SOURCE)
        compose.waitUntil(10_000L) { firstFrames(returnCursor).size == 1 }
        assertEquals(chat.active.label, compose.runOnUiThread { app.activeAccountRef })
        compose.runOnIdle { app.shortcutSwitchWarmCache.clear() }
        val cold = tapAndMeasure(app, runtime, target, expectedReads = 1)
        return "warm_ms=${warm.elapsedMs} cold_ms=${cold.elapsedMs} warm_full_reads=0 cold_full_reads=1 " +
            "warm_unread_filter_reads=${warm.readsAfterSwitch} cold_unread_filter_reads=${cold.readsAfterSwitch}"
    }

    /** Times the refill after one return to the app, with catch-up held for [holdMs]. */
    private suspend fun measureForeground(
        app: WhiteNoiseAppState,
        runtime: RuntimeProbe,
        holdMs: Long,
    ): String {
        val readsAtStart = runtime.reads.size
        val traceCursor = PerformanceDiagnostics.exportLines().size
        val probe = CatchUpProbe(traceCursor, holdMs)
        check(runtime.catchUp.compareAndSet(null, probe))
        try {
            val began =
                withContext(Dispatchers.Main.immediate) {
                    check(!app.appInForeground && app.shortcutSwitchWarmCache.sizeForTest() == 0)
                    SystemClock.elapsedRealtime().also { app.setAppInForeground(true) }
                }
            awaitStage("foreground catch-up and inactive refill") {
                probe.times.isCompleted && app.shortcutSwitchWarmCache.sizeForTest() == 1
            }
            val ready = SystemClock.elapsedRealtime()
            val times = probe.times.await()
            val reads = runtime.reads.drop(readsAtStart)
            val read = reads.single()
            assertEquals(FILLER_ROWS + 1, withTimeout(1_000L) { read.rows.await() })
            check(read.startMs >= times.returned)
            val starts = traceLines(traceCursor, "op=sync_catch_up", "phase=account_catch_up_start")
            assertEquals(probe.startMarker.await(), starts.single())
            val retries = traceLines(traceCursor, "op=sync_catch_up", "phase=account_catch_up_retry")
            val returns = traceLines(traceCursor, "op=sync_catch_up", "phase=account_catch_up_returned")
            assertEquals("foreground", traceValue(returns.single(), "trigger"))
            assertEquals("success", traceValue(returns.single(), "result"))
            check(retries.isEmpty() && times.nativeStart - times.entered >= holdMs)
            return "hold_ms:${times.nativeStart - times.entered},native_ms:${times.returned - times.nativeStart}," +
                "resume_to_read_ms:${read.startMs - began},native_return_to_ready_ms:${ready - times.returned}," +
                "resume_to_ready_ms:${ready - began},full_reads:${reads.size}"
        } finally {
            check(runtime.catchUp.compareAndSet(probe, null))
            if (holdMs == 0L) {
                withContext(Dispatchers.Main.immediate) { app.setAppInForeground(false) }
            }
        }
    }

    /** Counts full reads while quiet and through five messages, one of which outdates a read in progress. */
    private suspend fun measureTraffic(
        app: WhiteNoiseAppState,
        runtime: RuntimeProbe,
        native: Marmot,
        chat: FixtureChat,
        watch: RefillWatch,
    ): String {
        val target = chat.inactive.label
        val cache = app.shortcutSwitchWarmCache
        val quietBefore = runtime.reads.size
        val quietStart = SystemClock.elapsedRealtime()
        delay((SEND_COUNT - 1L) * SEND_INTERVAL_MS)
        val quietMs = SystemClock.elapsedRealtime() - quietStart
        val quietReads = runtime.reads.size - quietBefore
        assertEquals("Reads without traffic: ${watch.since(quietStart)}", 0, quietReads)
        assertEquals(1, cache.sizeForTest())
        val held = HeldRead { cache.invalidationVersion(target) }
        check(runtime.holdRead.compareAndSet(null, held))
        try {
            val began = SystemClock.elapsedRealtime()
            withTimeout(18_000L) {
                repeat(SEND_COUNT) { index ->
                    val due = began + index * SEND_INTERVAL_MS
                    val delayMs = due - SystemClock.elapsedRealtime()
                    if (delayMs > 0) delay(delayMs)
                    check(SystemClock.elapsedRealtime() - due <= 500L) { "Traffic schedule missed at sample $index" }
                    val version = cache.invalidationVersion(target)
                    val text = "Fixture traffic $index"
                    native.sendText(chat.active.label, chat.group, text)
                    awaitStage("acknowledged traffic projection $index") {
                        native.chatListRow(target, chat.group)?.lastMessage?.plaintext == text &&
                            cache.invalidationVersion(target) > version
                    }
                    if (index == 0) withTimeout(2_250L) { held.versionAtReturn.await() }
                    if (index == 1) {
                        check(app.activeAccountRef == chat.active.label && cache.sizeForTest() == 0)
                        check(held.versionAtReturn.await() <= version && cache.invalidationVersion(target) > version)
                        check(held.release.complete(Unit))
                    }
                }
            }
            val ended = SystemClock.elapsedRealtime()
            awaitStage("post-traffic inactive refill", SETTLE_TIMEOUT_MS) { cache.sizeForTest() == 1 }
            val parked = held.read.await()
            assertEquals(FILLER_ROWS + 1, withTimeout(1_000L) { parked.rows.await() })
            val reads = runtime.reads.drop(quietBefore)
            val traffic = reads.count { it.startMs in began..ended }
            check(traffic >= 1 && reads.size >= 2 && reads.first() === parked)
            return "rows=${FILLER_ROWS + 1} archived=$ARCHIVED_ROWS quiet_ms=$quietMs quiet_reads=$quietReads " +
                "messages=$SEND_COUNT traffic_ms=${ended - began} traffic_full_reads=$traffic " +
                "through_refill_reads=${reads.size} " +
                "proven_stale_discard=1 further_discard_count=unclassified"
        } finally {
            runtime.holdRead.compareAndSet(held, null)
            held.release.complete(Unit)
        }
    }

    /**
     * Taps [target] and returns the time to its first frame, requiring [expectedReads] full reads for the switch.
     * The mounted chat list then reads the same list once more for its unread filter; that read is reported apart.
     * A second such read within [EXTRA_READ_WATCH_MS] fails the measurement.
     */
    private fun tapAndMeasure(
        app: WhiteNoiseAppState,
        runtime: RuntimeProbe,
        target: String,
        expectedReads: Int,
    ): SwitchSample {
        val cursor = PerformanceDiagnostics.exportLines().size
        val before = runtime.reads.size
        assertEquals(if (expectedReads == 0) 1 else 0, app.shortcutSwitchWarmCache.sizeForTest())
        tapAccount(target)
        compose.waitUntil(10_000L) { firstFrames(cursor).isNotEmpty() }
        assertEquals(target, compose.runOnUiThread { app.activeAccountRef })
        awaitDisplayed(SHARED)
        compose.onNodeWithText("Fixture traffic ${SEND_COUNT - 1}", substring = true).assertIsDisplayed()
        compose.onNodeWithText(SOURCE).assertDoesNotExist()
        val frame = firstFrames(cursor).single()
        compose.waitUntil(10_000L) {
            traceLines(cursor, "op=unread_prepare", "phase=unread_snapshot_read").isNotEmpty()
        }
        SystemClock.sleep(EXTRA_READ_WATCH_MS)
        val (afterSwitch, forSwitch) = runtime.reads.drop(before).partition { it.targetWasActive }
        assertEquals("Reads made for the switch", expectedReads, forSwitch.size)
        check(afterSwitch.size <= 1) { "The chat list read everything ${afterSwitch.size} times after the switch" }
        return SwitchSample(traceValue(frame, "elapsed_ms").toLong(), afterSwitch.size)
    }

    /** Taps the shortcut avatar of [target]. */
    private fun tapAccount(target: String) {
        compose
            .onNodeWithTag(otherAccountAvatarTag(target), useUnmergedTree = true)
            .assertIsDisplayed()
            .performTouchInput { click() }
    }

    /** Waits until [text] is on screen. */
    private fun awaitDisplayed(text: String) {
        compose.waitUntil(10_000L) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private companion object {
        const val SOURCE = "Fixture source"
        const val SHARED = "Fixture shared"
        const val FILLER_ROWS = 64
        const val ARCHIVED_ROWS = 12
        const val SEND_COUNT = 5
        const val SEND_INTERVAL_MS = 2_500L
        const val HOLD_MS = 3_000L

        /** Time in which another read of the whole list after a switch would still be counted. */
        const val EXTRA_READ_WATCH_MS = 2_000L

        /** Opens the native runtime with loopback relays allowed. */
        fun openRuntime(
            root: File,
            relays: List<String>,
        ) = Marmot.newWithConfiguration(
            root.absolutePath,
            relays,
            MarmotOptions(
                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                deployment = marmotDeploymentWhiteNoise(),
            ),
        )

        /** Fails with [stage] when [ready] is not true within [limitMs]. */
        suspend fun awaitStage(
            stage: String,
            limitMs: Long = 12_000L,
            ready: suspend () -> Boolean,
        ) {
            check(
                withTimeoutOrNull(limitMs) {
                    while (!ready()) delay(50L)
                    true
                } == true,
            ) { stage }
        }

        /** Successful first frames of an account switch after [cursor]. */
        fun firstFrames(cursor: Int): List<String> {
            val fields = arrayOf("op=account_switch", "phase=first_local_frame", "result=success")
            return traceLines(cursor, *fields)
        }

        /** Logs the result of [sample], or its failure, under [name]. */
        suspend fun metric(
            name: String,
            sample: suspend () -> String,
        ) {
            val values =
                try {
                    sample()
                } catch (failure: Throwable) {
                    Log.i("WN5933", "metric=$name result=fail")
                    throw failure
                }
            Log.i("WN5933", "metric=$name result=pass $values")
        }
    }
}
