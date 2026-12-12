package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.Service
import android.os.PowerManager
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.PersistentDisplayThumbnails
import dev.ipf.whitenoise.android.media.sandbox.MediaWorkerResidency
import dev.ipf.whitenoise.android.media.sandbox.RawPcmDevice
import dev.ipf.whitenoise.android.media.sandbox.RawPcmOutput
import dev.ipf.whitenoise.android.notifications.ForegroundStartTrigger
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.foregroundStartReturnMode
import dev.ipf.whitenoise.android.notifications.testProfile
import dev.ipf.whitenoise.android.ui.qr.QrLuminanceCrop
import dev.ipf.whitenoise.android.ui.qr.copyQrLuminance
import dev.ipf.whitenoise.android.updates.AppUpdateWorker
import dev.ipf.whitenoise.android.updates.automaticUpdateNetworkAllowed
import dev.ipf.whitenoise.android.widget.ConversationWidgetChoice
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

/** Deterministic invariants backing the Android Kotlin battery-efficiency hill climb. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class BatteryEfficiencyInvariantsTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val testKey: SecretKey = testAesKey()

    @Before
    fun setUp() {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @After
    fun tearDown() {
        PushTokenStore.installKeyProvider(null)
        ConversationWidgetConfiguration.installKeyProvider(null)
        MediaWorkerResidency.showUiForTest()
    }

    @Test
    fun pushDrainPreservesFullTimeoutAndAvoidsClippingLateNotifications() =
        runTest {
            val signals = MutableSharedFlow<Long>()
            val emitter =
                launch {
                    delay(4_500L)
                    signals.emit(1L)
                }
            val drained =
                awaitNotificationPushDrain(
                    sequenceBeforeStart = 0L,
                    notificationDrainSignals = signals,
                    timeoutMs = 10_000L,
                    startRuntime = { true },
                    keepConnected = { false },
                )
            emitter.join()
            assertTrue("late notification within outer timeout must drain completely", drained)
            assertEquals("drain waiter must release flow subscription", 0, signals.subscriptionCount.value)
        }

    @Test
    fun oneShotForegroundStartsDoNotRequestStickyRestart() {
        val sticky = Service.START_STICKY
        val notSticky = Service.START_NOT_STICKY
        assertEquals(sticky, foregroundStartReturnMode(false, ForegroundStartTrigger.PushWake, false, false))
        assertEquals(notSticky, foregroundStartReturnMode(true, ForegroundStartTrigger.SystemWake, false, false))
        assertEquals(sticky, foregroundStartReturnMode(true, ForegroundStartTrigger.SystemWake, false, null))
        assertEquals(sticky, foregroundStartReturnMode(false, ForegroundStartTrigger.PushWake, false, true))
        assertEquals(sticky, foregroundStartReturnMode(false, ForegroundStartTrigger.UserToggle, true, false))
    }

    @Test
    fun pushTokenStoreSkipsNoOpEncryptedWritesAndFsyncs() {
        val provider = TestCountingKeyProvider(testKey)
        PushTokenStore.installKeyProvider(provider)
        val store = PushTokenStore.create(context)
        store.setToken("tok-1")
        assertEquals("tok-1", store.lastToken())
        val usesAfterInitialWrite = provider.uses

        repeat(5) { assertTrue(store.completeRegistrationSyncIfCurrent(token = null) { true }) }
        assertEquals("absent pending marker must not re-encrypt", usesAfterInitialWrite, provider.uses)
    }

    @Test
    fun keystoreSecretKeyProviderSharesEqualityByAlias() {
        val first = AndroidKeystoreSecretKeyProvider("alias.a")
        val second = AndroidKeystoreSecretKeyProvider("alias.a")
        val other = AndroidKeystoreSecretKeyProvider("alias.b")
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertFalse(first == other)
    }

    @Test
    fun automaticUpdateChecksRespectBatteryNotLowAndPowerSaveMode() {
        val power = context.getSystemService(PowerManager::class.java)
        shadowOf(power).setIsPowerSaveMode(true)
        assertFalse("Battery Saver must defer automatic update fetches", automaticUpdateNetworkAllowed(context))
        shadowOf(power).setIsPowerSaveMode(false)
        if (BuildConfig.SELF_UPDATE_ENABLED) {
            AppUpdateWorker.schedule(context)?.result?.get()
            val work =
                WorkManager
                    .getInstance(context)
                    .getWorkInfosForUniqueWork("darkmatter-zapstore-update-check")
                    .get()
                    .single()
            assertTrue("AppUpdateWorker must require battery-not-low", work.constraints.requiresBatteryNotLow())
        }
    }

    @Test
    fun indefiniteManualNotificationProfileStopsDisplayTicker() {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        val prefs = context.privatePrefs("battery-profile-indefinite")
        prefs.edit().putString("state.v1", "{\"profiles\":[]}").commit()
        val now = 1_800_000_000_000L
        var reads = 0
        val store =
            NotificationProfilePreferences(
                context = context,
                preferences = prefs,
                clock = { (now + scheduler.currentTime).also { reads += 1 } },
                displayScope = scope,
            )
        try {
            assertTrue(store.save(testProfile("focus")))
            assertTrue(store.turnOn("focus", untilMs = null))
            val collector = scope.launch { store.activeForDisplay.collect() }
            scheduler.runCurrent()
            val readsAfterInitial = reads
            scheduler.advanceTimeBy(10L * 60_000L)
            scheduler.runCurrent()
            assertEquals("indefinite profile with no schedules must not wake every minute", readsAfterInitial, reads)
            collector.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun foregroundSweepWaitReturnsNullWithoutDeadlinesAndExactFutureDelay() {
        assertNull(DisappearingMessageSweep.nextForegroundSweepWaitMillis(1_000_000L, emptyList()))
        val noExpiry = listOf(DisappearingMessageSweep.LocalExpiryRow(timelineAtSeconds = 940uL))
        assertNull(DisappearingMessageSweep.nextForegroundSweepWaitMillis(1_000_000L, noExpiry))
        val expiry = DisappearingMessageSweep.LocalExpiryRow(1_000uL, expiresAtLocalSeconds = 1_000uL + 7uL * 86_400uL)
        val sevenDaysAhead = DisappearingMessageSweep.nextForegroundSweepWaitMillis(1_000_000L, listOf(expiry))
        assertEquals(7L * 86_400_000L, sevenDaysAhead)
    }

    @Test
    fun widgetConfigurationTracksMutationVersionForRefreshValidation() =
        runBlocking {
            ConversationWidgetConfiguration.installKeyProvider(fixedKeyProvider(testKey))
            val store = ConversationWidgetConfiguration(context)
            val beforeSave = store.currentMutationVersion()
            assertTrue(store.save(42, ConversationWidgetChoice("acct-1")))
            val afterSave = store.currentMutationVersion()
            assertTrue("save advances seqlock to even", afterSave > beforeSave && (afterSave and 1L) == 0L)
            assertEquals("reads must not advance mutation version", afterSave, store.currentMutationVersion())
            assertEquals("acct-1", store.read(42)?.account)
            store.remove(42)
            val afterRemove = store.currentMutationVersion()
            assertTrue("remove advances seqlock to even", afterRemove > afterSave && (afterRemove and 1L) == 0L)
        }

    @Test
    fun mediaResidencyAndThumbnailPrepareAreBatterySafe() {
        MediaWorkerResidency.attach(context)
        MediaWorkerResidency.trim(hidden = true)
        assertTrue("background trim must treat UI as hidden until an Activity starts", MediaWorkerResidency.uiHidden)
        MediaWorkerResidency.showUiForTest()
        assertFalse("showing UI must clear hidden residency flag", MediaWorkerResidency.uiHidden)

        val cacheDir = File(context.cacheDir, "battery-thumb-prepare-${System.nanoTime()}").apply { mkdirs() }
        val keyGets = AtomicInteger(0)
        val provider = DiskByteCacheKeyProvider { testKey.also { keyGets.incrementAndGet() } }
        DiskByteCache(cacheDir, PersistentDisplayThumbnails.MAX_BYTES, provider, durableSync = false)
            .put("k1", byteArrayOf(1, 2, 3, 4))
        val keyGetsAfterPut = keyGets.get()
        val reopened = DiskByteCache(cacheDir, PersistentDisplayThumbnails.MAX_BYTES, provider, durableSync = false)
        PersistentDisplayThumbnails(reopened).prepare()
        assertEquals(keyGetsAfterPut + 1, keyGets.get())
        cacheDir.deleteRecursively()
    }

    @Test
    fun rawPcmOutputAndQrLuminanceEliminateHotLoopChurn() {
        val thresholdCalls = AtomicInteger(0)
        val capacityReads = AtomicInteger(0)
        val device =
            object : RawPcmDevice {
                override val normalFrames = 2000
                override val capacityFrames: Int get() = 2000.also { capacityReads.incrementAndGet() }
                override val legacyPriming = true
                override var fallbackPresentationLatencyMs = 0L
                override var presentationRouteGeneration = 1
                private var head = 0

                override fun startThresholdOne(): Boolean = true.also { thresholdCalls.incrementAndGet() }

                override fun resize(frames: Int) = frames.coerceAtLeast(16)

                override fun headPosition() = head

                override fun presentationFrames(mixerHead: Long): Long? = null

                override fun write(
                    buffer: ByteBuffer,
                    byteCount: Int,
                ): Int {
                    buffer.position(buffer.position() + byteCount)
                    head += byteCount / 2
                    return byteCount
                }

                override fun writeSilence(
                    bytes: ByteArray,
                    byteCount: Int,
                ) = byteCount

                override fun play() = Unit

                override fun pause() = Unit

                override fun volume(value: Float) = Unit

                override fun close() = Unit
            }
        val output = RawPcmOutput(sampleRate = 16_000, channels = 1, device = device)
        output.play()
        val pcm = ByteArray(320)
        repeat(20) {
            output.write(pcm, 0, pcm.size)
            output.prepareForWait(false)
        }
        assertEquals("startThresholdOne must be called once per route generation", 1, thresholdCalls.get())
        assertEquals("capacityFrames checked in init only while route is unchanged", 2, capacityReads.get())
        device.presentationRouteGeneration = 2
        output.prepareForWait(false)
        assertEquals("route change must re-verify startThresholdOne", 2, thresholdCalls.get())
        output.close()

        val scratch = ByteArray(6)
        val buf = ByteBuffer.wrap(ByteArray(12) { it.toByte() })
        val crop = QrLuminanceCrop(1, 0, 3, 2)
        val copied = copyQrLuminance(buf, rowStride = 4, pixelStride = 1, crop = crop, reuse = scratch)
        assertSame("copyQrLuminance must reuse matching scratch buffer", scratch, copied)
    }
}
