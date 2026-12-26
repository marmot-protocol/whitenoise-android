package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.PushWakeRecoveryHost
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** Shared one-shot push delivery lifecycle for push-wake recovery Robolectric suites. */
abstract class PushWakeDeliveryTestBase {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    protected val app: Application
        get() = RuntimeEnvironment.getApplication()

    protected open val clearNotificationsBeforeEach: Boolean = false
    private var previousKeepConnected = false

    /** Model one-shot push delivery explicitly; the platform preference defaults to enabled. */
    @Before
    fun useOneShotPushDelivery() {
        if (clearNotificationsBeforeEach) {
            app.getSystemService(NotificationManager::class.java).cancelAll()
        }
        previousKeepConnected = BackgroundConnectionPreferences.isEnabled(app)
        BackgroundConnectionPreferences.setEnabled(app, false)
    }

    /** Restore platform preferences so this fixture cannot change another scenario's delivery mode. */
    @After
    fun restoreDeliveryMode() {
        BackgroundConnectionPreferences.setEnabled(app, previousKeepConnected)
    }
}

/** Single-threaded storage dispatcher that pauses selected dispatches until released. */
internal class StorageDispatchGate(
    threadName: String,
    holdAfterNative: Boolean = true,
    heldDispatches: Set<Int> = setOf(1),
) : AutoCloseable {
    private val nativeReturned = AtomicBoolean(!holdAfterNative)
    private val dispatches = AtomicInteger()
    private val entered = heldDispatches.associateWith { CountDownLatch(1) }
    private val releases = heldDispatches.associateWith { CountDownLatch(1) }
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, threadName) }
    private val underlying = executor.asCoroutineDispatcher()

    val dispatcher: CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                underlying.dispatch(context) {
                    val index = if (nativeReturned.get()) dispatches.incrementAndGet() else 0
                    val release = releases[index]
                    if (release != null) {
                        entered.getValue(index).countDown()
                        release.awaitSignal()
                    }
                    block.run()
                }
            }
        }

    /** Unlocks post-native dispatch counting once native catch-up returns. */
    fun markNativeReturned() {
        nativeReturned.set(true)
    }

    /** Waits until the numbered dispatch reaches its pause point. */
    suspend fun awaitDispatch(index: Int = 1) {
        awaitLatch(entered.getValue(index))
    }

    /** Releases a paused dispatch. */
    fun release(index: Int = 1) {
        releases.getValue(index).countDown()
    }

    /** Releases every paused dispatch so fixture teardown never waits behind a held gate. */
    fun releaseAll() {
        releases.values.forEach(CountDownLatch::countDown)
    }

    override fun close() {
        releaseAll()
        underlying.close()
        executor.shutdownNow()
    }
}

/** Runs [block] against [gate], releasing held dispatches before clearing [store] and closing [fixture]. */
internal inline fun withGatedPushWakeFixture(
    gate: StorageDispatchGate,
    store: PushTokenStore,
    fixture: NotificationBootstrapTestFixture,
    block: () -> Unit,
) {
    gate.use {
        withPushWakeFixture(store, fixture, onBeforeCleanup = gate::releaseAll, block = block)
    }
}

/** Keys touched within one SharedPreferences edit batch before commit. */
internal class PreferenceEditRecord {
    val putInts = mutableSetOf<String?>()
    val putLongs = mutableSetOf<String?>()
    val removed = mutableSetOf<String?>()
}

/** Wraps [delegate] so [onCommit] can observe or fail commits based on the keys touched in the batch. */
internal fun interceptPreferenceCommits(
    delegate: SharedPreferences,
    onCommit: (PreferenceEditRecord, commitDelegate: () -> Boolean) -> Boolean,
): SharedPreferences =
    object : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            val record = PreferenceEditRecord()
            return object : SharedPreferences.Editor by editor {
                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor =
                    apply {
                        record.putInts += key
                        editor.putInt(key, value)
                    }

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor =
                    apply {
                        record.putLongs += key
                        editor.putLong(key, value)
                    }

                override fun remove(key: String?): SharedPreferences.Editor =
                    apply {
                        record.removed += key
                        editor.remove(key)
                    }

                override fun commit(): Boolean = onCommit(record, editor::commit)
            }
        }
    }

/** Opens and clears a private preferences file for one isolated test case. */
internal fun clearedPreferences(
    context: Context,
    name: String,
): SharedPreferences =
    context.getSharedPreferences(name, Context.MODE_PRIVATE).apply {
        edit().clear().commit()
    }

/** Suspends until [latch] opens or [timeoutMs] elapses. */
internal suspend fun awaitLatch(
    latch: CountDownLatch,
    timeoutMs: Long = 5_000L,
) {
    withTimeout(timeoutMs) {
        while (latch.count > 0L) delay(10L)
    }
}

/** Advances network identity on the main looper while pumping scheduled work. */
internal suspend fun NotificationBootstrapTestFixture.advanceNetworkIdentityOnMain() {
    runWithMainLooperPumping {
        withContext(Dispatchers.Main.immediate) { advanceNetworkIdentity() }
    }
}

/** Runs [block] while always running [onBeforeCleanup], clearing pending push-wake markers, and closing [fixture]. */
internal inline fun withPushWakeFixture(
    store: PushTokenStore,
    fixture: NotificationBootstrapTestFixture,
    onBeforeCleanup: () -> Unit = {},
    block: () -> Unit,
) {
    try {
        block()
    } finally {
        onBeforeCleanup()
        store.clearPendingPushWakeCatchUp()
        fixture.close()
    }
}

/** Starts one privacy-safe push diagnostics trace for [block] and releases the global owner afterwards. */
internal inline fun <T> withPushWakeDiagnostics(
    priority: PushWakePriority = PushWakePriority.Normal,
    block: () -> T,
): T {
    ShadowLog.clear()
    PerformanceDiagnostics.start()
    PushWakeDiagnostics.received(priority, priority, deleted = false)
    return try {
        block()
    } finally {
        PerformanceDiagnostics.stop()
        PushWakeDiagnostics.complete()
    }
}

/** Wraps [executor] so tests can confirm a queued transfer has been enqueued while [occupied] is held. */
internal fun countingTransferDispatcher(
    executor: ExecutorService,
    occupied: CountDownLatch,
    queued: CountDownLatch,
): CoroutineDispatcher {
    val delegate = executor.asCoroutineDispatcher()
    return object : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val queuedWhileOccupied = occupied.count == 0L
            delegate.dispatch(context, block)
            if (queuedWhileOccupied) queued.countDown()
        }
    }
}

/** Builds a `PushWakeRecoveryHost` executing `marmotTransfer` on [transferDispatcher] with mutable network state. */
internal fun queuedCatchUpHost(
    delegate: PushWakeRecoveryHost,
    networkGeneration: AtomicLong,
    transferDispatcher: CoroutineDispatcher,
    nativeCatchUpCalls: AtomicInteger,
): PushWakeRecoveryHost {
    val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "catchUpAccounts" -> {
                    nativeCatchUpCalls.incrementAndGet()
                    Unit
                }
                CATCH_UP_WITH_ID_METHOD -> {
                    nativeCatchUpCalls.incrementAndGet()
                    0UL
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface
    return object : PushWakeRecoveryHost by delegate {
        override val activeAccountRef: String = "personal"

        override fun captureNetworkGeneration() = networkGeneration.get()

        override fun isNetworkGenerationCurrent(generation: Long) = generation == networkGeneration.get()

        override suspend fun <T> marmotTransfer(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = withContext(transferDispatcher) { marmot.block() }
    }
}
