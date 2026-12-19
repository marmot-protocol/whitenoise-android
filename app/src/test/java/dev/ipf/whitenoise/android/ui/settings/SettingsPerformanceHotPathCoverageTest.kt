package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.state.AppHostSettings
import dev.ipf.whitenoise.android.state.AppHostSettingsHost
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.HostPerformanceAttempt
import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.observedNativePushCapability
import dev.ipf.whitenoise.android.state.refreshNativePushCapabilityInBackground
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.observeLifecycleEvent
import dev.ipf.whitenoise.android.ui.qr.QrCodeImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.atomic.AtomicInteger

/**
 * Guards the Settings navigation and rendering performance invariants (#5693):
 * rest-frame capture gating, Light/Dark contour skip, cached off-main push capability,
 * query-independent TrustedPeople projection, non-doubling ON_RESUME attach, concurrent
 * KeyPackages load, O(1) folder mute checks, bulk auto-download reset, and vector QR rendering.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsPerformanceHotPathCoverageTest {
    @get:Rule val rule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    /** (a) AMOLED drawSettledFrame records once at rest and does not double-draw repeated unchanged rest frames. */
    @Test fun amoledSettledFrameDoesNotDoubleDrawOnRepeatedRestFrames() {
        val morph = SettingsCardMorph(fullScreen = true)
        val tick = mutableIntStateOf(0)
        var hostDraws = 0
        var contentDraws = 0
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            tick.intValue
                            hostDraws++
                            drawContent()
                        }.settingsCardMorphHost(morph, SettingsMorphColors(Color.Black, Color.Black, Color.White)),
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .drawWithContent {
                                contentDraws++
                                drawContent()
                            }.background(Color.Red),
                    )
                }
            }
        }
        // First settled frame captures once (1 live draw + 1 Picture recording = 1 extra content draw).
        rule.onRoot().captureToImage()
        val afterFirstSettle = contentDraws - hostDraws
        assertEquals("first settled frame records once", 1, afterFirstSettle)

        // Repeated unchanged rest frames (ripples, toggles, cursor blinks) must not re-record.
        repeat(4) {
            rule.runOnIdle { tick.intValue++ }
            rule.onRoot().captureToImage()
        }
        assertEquals("repeated rest frames must not double-draw", afterFirstSettle, contentDraws - hostDraws)
    }

    /** (b) Light and Dark themes skip AMOLED row and detail-surface contour registration. */
    @Test fun lightAndDarkSkipAmoledRowAndDetailSurfaceContourRegistration() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        rule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                    SettingsGroup(destination = "detail", surface = "detail-group") {
                        row("first") { context ->
                            SettingsAction(context = context, title = "Row", onClick = {}, leading = null)
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        assertTrue("Light detail route must not register destinations", page.destinations.isEmpty())
        assertTrue("Light detail route must not register row contours", page.rows.isEmpty())

        val registrationSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/SettingsPageMorphRegistration.kt")
        val rowBody = registrationSource.functionBody("rememberSettingsNativeRow")
        assertTrue(
            "rememberSettingsNativeRow must gate registration on AMOLED theme",
            "isAmoledSurfaceTheme()" in rowBody && "return Modifier" in rowBody,
        )
    }

    /** (c) NotificationDeliveryController serves cached NativePushCapability without synchronous Main IPC. */
    @Test fun notificationDeliveryControllerServesCachedCapabilityWithoutMainThreadIpc() {
        val resolverCalls = AtomicInteger(0)
        val calledOnMain = mutableListOf<Boolean>()
        val mainThread = Thread.currentThread()
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
                nativePushCapabilityResolver = {
                    resolverCalls.incrementAndGet()
                    calledOnMain += (Thread.currentThread() === mainThread)
                    NativePushCapability.Available
                },
            )
        try {
            val controller = appState.notificationDelivery
            // First UI read must not synchronously invoke the resolver on Main.
            controller.observedNativePushCapability()
            assertTrue(
                "observedNativePushCapability must not run resolver synchronously on Main",
                calledOnMain.none { it },
            )

            // Wait for background IO refresh to populate Compose state on Main looper.
            waitForMainCondition {
                controller.nativePushCapabilityCache.capability == NativePushCapability.Available
            }
            val afterWarm = resolverCalls.get()
            assertEquals(NativePushCapability.Available, controller.observedNativePushCapability())
            assertEquals("cached UI read must not re-invoke resolver", afterWarm, resolverCalls.get())

            // Explicit background refresh runs off Main.
            controller.refreshNativePushCapabilityInBackground()
            waitForMainCondition { resolverCalls.get() > afterWarm }
            assertTrue("background capability refresh must run off Main", calledOnMain.none { it })

            val notificationsSource =
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/NotificationsScreen.kt")
            assertFalse(
                "NotificationsScreen must not call synchronous refreshNotificationBatteryPolicy",
                "refreshNotificationBatteryPolicy()" in notificationsSource,
            )
            assertTrue(
                "NotificationsScreen must use refreshNotificationBatteryPolicyInBackground",
                "refreshNotificationBatteryPolicyInBackground()" in notificationsSource,
            )

            val searchContentSource =
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/SettingsSearchContent.kt")
            assertFalse(
                "SettingsSearchContent must not call synchronous appState.nativePushCapability() in composition",
                "appState.nativePushCapability()" in searchContentSource,
            )
            assertTrue(
                "SettingsSearchContent must read observedNativePushCapability()",
                "observedNativePushCapability()" in searchContentSource,
            )
        } finally {
            appState.mutationsScope.cancel()
        }
    }

    /** (c3) Opening Settings Home evaluates settingsSearchEligibility without synchronous Main Play Services IPC. */
    @Test fun settingsSearchEligibilityNeverRunsPlayServicesIpcOnMain() {
        val resolverCalls = AtomicInteger(0)
        val calledOnMain = mutableListOf<Boolean>()
        val mainThread = Thread.currentThread()
        var latestPushAvailable = false
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
                nativePushCapabilityResolver = {
                    resolverCalls.incrementAndGet()
                    calledOnMain += (Thread.currentThread() === mainThread)
                    NativePushCapability.Available
                },
            )
        val owner =
            object : LifecycleOwner {
                val registry = LifecycleRegistry.createUnsafe(this)
                override val lifecycle: Lifecycle get() = registry
            }
        owner.registry.currentState = Lifecycle.State.RESUMED
        try {
            rule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        latestPushAvailable = settingsSearchEligibility(appState, searchOpen = false).pushAvailable
                    }
                }
            }
            waitForMainCondition {
                appState.notificationDelivery.nativePushCapabilityCache.capability == NativePushCapability.Available
            }
            rule.waitForIdle()
            assertTrue("settingsSearchEligibility must resolve push capability off Main", calledOnMain.none { it })
            assertTrue("background capability warm must publish pushAvailable", latestPushAvailable)
            assertEquals("already-resumed mount should resolve capability once", 1, resolverCalls.get())

            rule.runOnIdle {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            waitForMainCondition { resolverCalls.get() == 2 }
            assertTrue("subsequent ON_RESUME refresh must run off Main", calledOnMain.none { it })
        } finally {
            appState.mutationsScope.cancel()
        }
    }

    /** (c2) A real ON_RESUME on NotificationDeliveryScreen refreshes NativePushCapability off-main. */
    @Test fun notificationDeliveryScreenRefreshesCapabilityOnRealResume() {
        val resolverCalls = AtomicInteger(0)
        val calledOnMain = mutableListOf<Boolean>()
        val mainThread = Thread.currentThread()
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
                nativePushCapabilityResolver = {
                    resolverCalls.incrementAndGet()
                    calledOnMain += (Thread.currentThread() === mainThread)
                    NativePushCapability.Available
                },
            )
        val owner =
            object : LifecycleOwner {
                val registry = LifecycleRegistry.createUnsafe(this)
                override val lifecycle: Lifecycle get() = registry
            }
        owner.registry.currentState = Lifecycle.State.RESUMED
        try {
            rule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        NotificationDeliveryScreen(appState = appState, onBack = {})
                    }
                }
            }
            waitForMainCondition { resolverCalls.get() >= 1 }
            val afterMount = resolverCalls.get()
            rule.runOnIdle {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            waitForMainCondition { resolverCalls.get() > afterMount }
            assertTrue("ON_RESUME capability refresh must run off Main", calledOnMain.none { it })
        } finally {
            appState.mutationsScope.cancel()
        }
    }

    /** (d) Typing a search query in TrustedPeopleScreen does not re-encode npubs for every contact. */
    @Test fun trustedPeopleQueryTypingDoesNotReprojectContacts() {
        val profileReads = AtomicInteger(0)
        val selfHex = "11".repeat(32)
        val aliceHex = "aa".repeat(32)
        val bobHex = "bb".repeat(32)
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("acct", selfHex)),
                activeAccountRef = "acct",
                profileDisplayNameReader = { hex ->
                    profileReads.incrementAndGet()
                    if (hex == aliceHex) "Alice" else "Bob"
                },
            ).also { state ->
                state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = "acct")
                state.runtimeMirrors.trustedFetch.installForTest(
                    accountRef = "acct",
                    status = TrustedFetchLoadStatus.Ready,
                    senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
                    trustedSenders = linkedSetOf(aliceHex, bobHex),
                )
            }
        try {
            rule.setContent { WhiteNoiseTheme { TrustedPeopleScreen(appState = appState, onBack = {}) } }
            rule.waitForIdle()
            val afterInitialProjection = profileReads.get()
            assertTrue("initial projection read profiles", afterInitialProjection > 0)

            rule.onNodeWithTag("trusted_people.search").performTextInput("ali")
            rule.waitForIdle()
            assertEquals(
                "typing a search query must filter cached entries without re-projecting npubs/profiles",
                afterInitialProjection,
                profileReads.get(),
            )
            rule.onNodeWithTag("trusted_people.row.$aliceHex").assertExists()
            rule.onNodeWithTag("trusted_people.row.$bobHex").assertDoesNotExist()
        } finally {
            appState.runtimeMirrors.trustedFetch.stop()
            appState.mutationsScope.cancel()
        }
    }

    /** (e) observeLifecycleEvent preserves default replay while skipInitialReplay suppresses mount double-fire. */
    @Test fun observeLifecycleEventOnResumeSkipsSyntheticInitialAttachReplay() {
        val owner =
            object : LifecycleOwner {
                val registry = LifecycleRegistry.createUnsafe(this)
                override val lifecycle: Lifecycle get() = registry
            }
        owner.registry.currentState = Lifecycle.State.RESUMED
        var defaultCount = 0
        var skippedCount = 0
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                observeLifecycleEvent(Lifecycle.Event.ON_RESUME) { defaultCount++ }
                observeLifecycleEvent(Lifecycle.Event.ON_RESUME, skipInitialReplay = true) { skippedCount++ }
            }
        }
        rule.waitForIdle()
        assertEquals("default observeLifecycleEvent keeps initial ON_RESUME replay", 1, defaultCount)
        assertEquals("skipInitialReplay = true suppresses initial ON_RESUME replay", 0, skippedCount)

        rule.runOnIdle {
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        rule.waitForIdle()
        assertEquals("default observer fires on real subsequent ON_RESUME", 2, defaultCount)
        assertEquals("skipInitialReplay observer fires on real subsequent ON_RESUME", 1, skippedCount)
    }

    /** (f1) KeyPackagesScreen loads inventory, device security status, and relay events concurrently. */
    @Test fun keyPackagesScreenLoadsConcurrently() {
        val inventoryStarted = CompletableDeferred<Unit>()
        val statusStarted = CompletableDeferred<Unit>()
        val eventsStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("acct", "22".repeat(32))),
                activeAccountRef = "acct",
            )
        try {
            rule.setContent {
                WhiteNoiseTheme {
                    KeyPackagesScreen(
                        appState = appState,
                        onBack = {},
                        loadKeyPackages = {
                            inventoryStarted.complete(Unit)
                            release.await()
                            emptyList()
                        },
                        loadDeviceSecurityStatus = {
                            statusStarted.complete(Unit)
                            release.await()
                            null
                        },
                        loadRelayEvents = {
                            eventsStarted.complete(Unit)
                            release.await()
                            emptyList()
                        },
                    )
                }
            }
            rule.waitUntil(5_000L) {
                inventoryStarted.isCompleted && statusStarted.isCompleted && eventsStarted.isCompleted
            }
            release.complete(Unit)
            rule.waitForIdle()
        } finally {
            appState.mutationsScope.cancel()
        }
    }

    /** (f2) Simultaneous initial relay health refreshes coalesce into one FFI read. */
    @Test fun simultaneousInitialRelayHealthRefreshesCoalesceIntoOneRead() =
        runBlocking {
            val healthReads = AtomicInteger(0)
            val readStarted = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            val emptyHealth = health()
            val state =
                AccountRelayHealthState(
                    account = "acct",
                    read = {
                        healthReads.incrementAndGet()
                        readStarted.complete(Unit)
                        finishRead.await()
                        emptyHealth
                    },
                    inboxCheck = { emptyHealth },
                )
            coroutineScope {
                val first = async { state.refresh(forceNew = false) }
                readStarted.await()
                val second = async { state.refresh(forceNew = false) }
                finishRead.complete(Unit)
                first.await()
                second.await()
            }
            assertEquals("simultaneous initial health reads must coalesce into one FFI call", 1, healthReads.get())
        }

    /** (f3) Bulk auto-download reset issues one preference write and one permission refresh. */
    @Test fun bulkAutoDownloadResetWritesPreferencesOnce() {
        val prefs = app.getSharedPreferences("perf-reset-test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        var prefWrites = 0
        var permissionRefreshes = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host =
                object : AppHostSettingsHost {
                    override val activeAccountRef: String = "acct"
                    override val mutationsScope: CoroutineScope = scope

                    override fun accountIdHex(accountRef: String): String = "33".repeat(32)

                    override fun persistHostSetting(edit: SharedPreferences.Editor.() -> Unit) {
                        prefWrites++
                        prefs.edit().apply(edit).commit()
                    }

                    override fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt =
                        error("not used by resetMediaAutoDownload")

                    override fun refreshNativeAttachmentPermissions(): Job? {
                        permissionRefreshes++
                        return null
                    }

                    override fun notifyAllowChatScreenshotsChanged(enabled: Boolean) = Unit

                    override fun presentTransient(
                        titleRes: Int,
                        kind: TransientNoticeKind,
                    ) = Unit
                }
            val settings = AppHostSettings(preferences = prefs, hostPreferenceCommitMutex = Mutex(), host = host)
            settings.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Mobile, true)
            settings.setMediaAutoDownload(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.Roaming, true)
            settings.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, false)
            prefWrites = 0
            permissionRefreshes = 0

            settings.resetMediaAutoDownload()
            assertEquals(MediaAutoDownloadMatrix.DEFAULT, settings.mediaAutoDownloadMatrix)
            assertEquals("bulk reset must issue exactly one preference write", 1, prefWrites)
            assertEquals("bulk reset must issue exactly one permission refresh", 1, permissionRefreshes)
        } finally {
            scope.cancel()
        }
    }

    /** (f4) Static guards for O(1) folder mute checks, moduleMatrix QR rendering, and lazy settings lists. */
    @Test fun hotPathSourceContractsHoldAcrossSettingsScreens() {
        val chatFoldersSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/ChatFoldersScreen.kt")
        val chatFolderCountsSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/ChatFolderCounts.kt")
        assertTrue(
            "ChatFolderCounts must use precomputed mutedIds set",
            "groupIdHex in mutedIds" in chatFolderCountsSource,
        )
        assertFalse(
            "ChatFoldersScreen must not linearly scan source.any for muted chats",
            "source.any {" in chatFoldersSource || "source.any {" in chatFolderCountsSource,
        )

        val qrImageSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/qr/QrCodeImage.kt")
        assertTrue("QrCodeImage must render from moduleMatrix", "QrCodeEncoder.moduleMatrix(" in qrImageSource)
        assertFalse("QrCodeImage must not allocate 900x900 pixel buffers", "QrCodeEncoder.pixels(" in qrImageSource)
        assertFalse("QrCodeImage must not show a Frame-1 spinner", "CircularProgressIndicator" in qrImageSource)

        val qrShareSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/share/QrShareCard.kt")
        assertTrue("QrShareCard must draw QR from moduleMatrix", "QrCodeEncoder.moduleMatrix(" in qrShareSource)
        assertFalse("QrShareCard must not allocate 900x900 pixel buffers", "QrCodeEncoder.pixels(" in qrShareSource)

        val identityQrSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/IdentityCodeComponents.kt")
        assertTrue("IdentityQrCode must cache a single Path via drawWithCache", "drawWithCache" in identityQrSource)

        val customEmojiSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/CustomEmojiScreen.kt")
        assertTrue("CustomEmojiScreen must use lazy itemsIndexed", "itemsIndexed(emoji.entries" in customEmojiSource)

        val blockedUsersSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/BlockedUsersScreen.kt")
        assertTrue("BlockedUsersScreen must use lazy itemsIndexed", "itemsIndexed(users" in blockedUsersSource)

        val trustedScreenSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/TrustedPeopleScreen.kt")
        assertTrue("TrustedPeopleScreen must use lazy itemsIndexed", "itemsIndexed(entries" in trustedScreenSource)
    }

    /** QrCodeImage renders synchronously on Frame 1 with its accessibility description and no spinner. */
    @Test fun qrCodeImageRendersSynchronouslyOnFirstFrame() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme {
                QrCodeImage(content = "marmot://profile/npub1${"q".repeat(58)}", contentDescription = "Profile QR")
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithContentDescription("Profile QR").assertExists()
    }

    /** Pumps the Robolectric main looper until [predicate] holds or [timeoutMs] elapses. */
    private fun waitForMainCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            ShadowLooper.idleMainLooper()
            if (predicate()) return
            if (System.nanoTime() >= deadline) {
                error("Timed out after ${timeoutMs}ms waiting for Main looper condition")
            }
            Thread.sleep(10L)
        }
    }
}
