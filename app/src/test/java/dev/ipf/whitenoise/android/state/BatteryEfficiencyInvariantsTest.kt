package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.Service
import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.MarmotClient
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
import org.junit.Assert.assertNotNull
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
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Deterministic invariants backing the Android Kotlin battery-efficiency hill climb.
 * Uses virtual time, counters, and direct state checks rather than wall-clock sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class BatteryEfficiencyInvariantsTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val testKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() {
        PushTokenStore.installKeyProvider(null)
        ConversationWidgetConfiguration.installKeyProvider(null)
        MediaWorkerResidency.showUiForTest()
    }

    /** Round 1: Push drain waits for notifications across the full outer timeout without clipping late arrivals. */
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

    /** Round 1: Native-push sync one-shots use START_NOT_STICKY when Keep Connected is off; PushWake stays sticky. */
    @Test
    fun oneShotForegroundStartsDoNotRequestStickyRestart() {
        assertEquals(
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = false,
                trigger = ForegroundStartTrigger.PushWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
        assertEquals(
            Service.START_NOT_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = true,
                trigger = ForegroundStartTrigger.SystemWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
        assertEquals(
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = true,
                trigger = ForegroundStartTrigger.SystemWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = null,
            ),
        )
        assertEquals(
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = false,
                trigger = ForegroundStartTrigger.PushWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = true,
            ),
        )
        assertEquals(
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = false,
                trigger = ForegroundStartTrigger.UserToggle,
                pendingUserOwnedStart = true,
                backgroundConnectionEnabled = false,
            ),
        )
    }

    /** Round 2: PushTokenStore skips redundant encrypted writes for absent pending sync markers. */
    @Test
    fun pushTokenStoreSkipsNoOpEncryptedWritesAndFsyncs() {
        PushTokenStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = testKey
            },
        )
        val store = PushTokenStore.create(context)
        store.setToken("tok-1")
        assertEquals("tok-1", store.lastToken())
        // A seal always changes the payload because its IV is random. Counting key uses would also count
        // another store that shares this process-wide provider and read cache.
        val payloadAfterInitialWrite = sealedPushTokenPayload()
        assertNotNull(payloadAfterInitialWrite)

        repeat(5) {
            assertTrue(store.completeRegistrationSyncIfCurrent(token = null) { true })
        }

        assertEquals(
            "absent pending marker must not re-encrypt",
            payloadAfterInitialWrite,
            sealedPushTokenPayload(),
        )
    }

    /** The encrypted push payload exactly as stored on disk. */
    private fun sealedPushTokenPayload(): String? =
        context
            .getSharedPreferences("whitenoise.push.tokens.keystore", Context.MODE_PRIVATE)
            .getString("payload", null)

    /** Round 2: AndroidKeystoreSecretKeyProvider value equality enables cache reuse across instances. */
    @Test
    fun keystoreSecretKeyProviderSharesEqualityByAlias() {
        val first = AndroidKeystoreSecretKeyProvider("alias.a")
        val second = AndroidKeystoreSecretKeyProvider("alias.a")
        val other = AndroidKeystoreSecretKeyProvider("alias.b")
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertFalse(first == other)
    }

    /** Round 2: AppUpdateWorker requires battery-not-low and automaticUpdateNetworkAllowed respects Battery Saver. */
    @Test
    fun automaticUpdateChecksRespectBatteryNotLowAndPowerSaveMode() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setDefaultNetworkActive(true)
        val accountsDir = File(File(context.filesDir, MarmotClient.ROOT_DIRECTORY), "accounts/battery-test")
        accountsDir.mkdirs()
        val power = context.getSystemService(PowerManager::class.java)
        try {
            shadowOf(power).setIsPowerSaveMode(false)
            assertTrue(
                "Eligible install with active network must allow automatic updates when Battery Saver is off",
                automaticUpdateNetworkAllowed(context),
            )
            shadowOf(power).setIsPowerSaveMode(true)
            assertFalse("Battery Saver must defer automatic update fetches", automaticUpdateNetworkAllowed(context))
        } finally {
            shadowOf(power).setIsPowerSaveMode(false)
            accountsDir.deleteRecursively()
        }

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

    /** Round 2: Indefinite manual notification profile with no schedules stops ticking instead of waking every 60s. */
    @Test
    fun indefiniteManualNotificationProfileStopsDisplayTicker() {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        val prefs = context.getSharedPreferences("battery-profile-indefinite", Context.MODE_PRIVATE)
        prefs.edit().putString("state.v1", "{\"profiles\":[]}").commit()
        val now = 1_800_000_000_000L
        var reads = 0
        val store =
            NotificationProfilePreferences(
                context = context,
                preferences = prefs,
                clock = {
                    reads += 1
                    now + scheduler.currentTime
                },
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

    /** Round 3: Foreground expiry sweep suspends without deadlines and avoids 60s cap for far futures. */
    @Test
    fun foregroundSweepWaitReturnsNullWithoutDeadlinesAndExactFutureDelay() {
        assertNull(
            DisappearingMessageSweep.nextForegroundSweepWaitMillis(
                nowMillis = 1_000_000L,
                rows = emptyList(),
            ),
        )
        assertNull(
            DisappearingMessageSweep.nextForegroundSweepWaitMillis(
                nowMillis = 1_000_000L,
                rows = listOf(DisappearingMessageSweep.LocalExpiryRow(timelineAtSeconds = 940uL)),
            ),
        )
        val sevenDaysAhead =
            DisappearingMessageSweep.nextForegroundSweepWaitMillis(
                nowMillis = 1_000_000L,
                rows =
                    listOf(
                        DisappearingMessageSweep.LocalExpiryRow(
                            timelineAtSeconds = 1_000uL,
                            expiresAtLocalSeconds = 1_000uL + 7uL * 86_400uL,
                        ),
                    ),
            )
        assertEquals(7L * 86_400_000L, sevenDaysAhead)
    }

    /** Round 4: ConversationWidgetConfiguration tracks mutations via seqlock to skip redundant reads. */
    @Test
    fun widgetConfigurationTracksMutationVersionForRefreshValidation() =
        runBlocking {
            ConversationWidgetConfiguration.installKeyProvider(
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey = testKey
                },
            )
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

    /** Round 5: Media residency trims hidden and display thumbnails prepare lazily without full payload decryption. */
    @Test
    fun mediaResidencyAndThumbnailPrepareAreBatterySafe() {
        MediaWorkerResidency.attach(context)
        MediaWorkerResidency.trim(hidden = true)
        assertTrue("background trim must treat UI as hidden until an Activity starts", MediaWorkerResidency.uiHidden)
        MediaWorkerResidency.showUiForTest()
        assertFalse("showing UI must clear hidden residency flag", MediaWorkerResidency.uiHidden)

        val cacheDir = File(context.cacheDir, "battery-thumb-prepare-${System.nanoTime()}").apply { mkdirs() }
        val keyGets = AtomicInteger(0)
        val disk =
            DiskByteCache(
                cacheDir = cacheDir,
                maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
                keyProvider =
                    DiskByteCacheKeyProvider {
                        keyGets.incrementAndGet()
                        testKey
                    },
                durableSync = false,
            )
        disk.put("k1", byteArrayOf(1, 2, 3, 4))
        val keyGetsAfterPut = keyGets.get()
        val reopenedDisk =
            DiskByteCache(
                cacheDir = cacheDir,
                maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
                keyProvider =
                    DiskByteCacheKeyProvider {
                        keyGets.incrementAndGet()
                        testKey
                    },
                durableSync = false,
            )
        val thumbs = PersistentDisplayThumbnails(reopenedDisk)
        thumbs.prepare()
        // prepare() authenticates metadata headers once in disk.prepare(), without full payload decryption.
        assertEquals(keyGetsAfterPut + 1, keyGets.get())
        cacheDir.deleteRecursively()
    }

    /** Round 6: RawPcmOutput checks threshold once per route generation; QR luminance reuses buffer. */
    @Test
    fun rawPcmOutputAndQrLuminanceEliminateHotLoopChurn() {
        val thresholdCalls = AtomicInteger(0)
        val capacityReads = AtomicInteger(0)
        val device =
            object : RawPcmDevice {
                override val normalFrames = 2000
                override val capacityFrames: Int
                    get() {
                        capacityReads.incrementAndGet()
                        return 2000
                    }
                override val legacyPriming = true
                override var fallbackPresentationLatencyMs = 0L
                override var presentationRouteGeneration = 1
                private var head = 0

                override fun startThresholdOne(): Boolean {
                    thresholdCalls.incrementAndGet()
                    return true
                }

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
        assertEquals(
            "startThresholdOne must be called once per route generation",
            1,
            thresholdCalls.get(),
        )
        assertEquals("capacityFrames checked in init only while route is unchanged", 2, capacityReads.get())
        device.presentationRouteGeneration = 2
        output.prepareForWait(false)
        assertEquals("route change must re-verify startThresholdOne", 2, thresholdCalls.get())
        output.close()

        val scratch = ByteArray(6)
        val buf = ByteBuffer.wrap(ByteArray(12) { it.toByte() })
        val copied =
            copyQrLuminance(buf, rowStride = 4, pixelStride = 1, crop = QrLuminanceCrop(1, 0, 3, 2), reuse = scratch)
        assertSame("copyQrLuminance must reuse matching scratch buffer", scratch, copied)
    }
}
