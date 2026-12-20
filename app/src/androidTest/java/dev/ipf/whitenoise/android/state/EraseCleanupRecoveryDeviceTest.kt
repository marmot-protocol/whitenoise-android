package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.ui.common.clearOwnedSensitiveClipboardBeforeStorageClear
import dev.ipf.whitenoise.android.ui.settings.ERASE_ALL_APP_DATA_FINISH_TAG
import dev.ipf.whitenoise.android.ui.settings.EraseAllAppDataChrome
import dev.ipf.whitenoise.android.ui.settings.EraseResumeResult
import dev.ipf.whitenoise.android.ui.settings.resumeEraseAllAppData
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Covers the recovery sheet on Android using the native account inventory and a private preference file. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class EraseCleanupRecoveryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** A recorded relay failure waits for one confirmation, including a retry after focus deferral. */
    @Test
    fun savedRelayFailureKeepsFinishAvailable() =
        withEmptyAccountState { state ->
            val report = failedRelayOutcome()
            assertTrue(state.markEraseAllFinishing())
            state.savePendingEraseCleanup(report)
            assertEquals(
                EraseResumeResult.Handled,
                resumeEraseAllAppData(state, onlyWhenIdle = true) {
                    error("the cleanup report must wait for Finish erasing")
                },
            )
            assertEquals(report, state.eraseAllAppData.outcome)
            val attempts = AtomicInteger()
            compose.setContent {
                WhiteNoiseTheme {
                    EraseAllAppDataChrome(state, finish = {
                        if (attempts.incrementAndGet() == 1) {
                            DeviceEraseResult.AwaitingWindow
                        } else {
                            DeviceEraseResult.Requested
                        }
                    })
                }
            }
            compose.onNodeWithText(FAILED_ACCOUNT_NAME).assertIsDisplayed()
            compose.onNodeWithText(RELAY_FAILURE).assertExists()
            assertEquals(0, attempts.get())
            compose.onNodeWithTag(ERASE_ALL_APP_DATA_FINISH_TAG).performClick()
            compose.waitUntil(5_000) { attempts.get() == 2 }
            compose.runOnIdle {
                assertTrue(state.eraseAllAppData.deviceClearRequested)
                assertNull(state.eraseAllAppData.outcome)
            }
        }

    /** A pending erase checks the Android clipboard when a dialog gains focus while the activity stays unfocused. */
    @Test
    fun savedCleanEraseResumesWhenAnotherAppWindowGetsFocus() =
        withEmptyAccountState { state ->
            val secondDialogOpen = mutableStateOf(false)
            val showEraseChrome = mutableStateOf(false)
            val firstDialogFocused = AtomicBoolean()
            val secondDialogFocused = AtomicBoolean()
            val deferred = AtomicBoolean()
            val requests = AtomicInteger()
            assertTrue(state.markEraseAllFinishing())
            state.savePendingEraseCleanup(EraseAllOutcome(accounts = emptyList(), accountsRemain = false))

            compose.setContent {
                WhiteNoiseTheme {
                    if (showEraseChrome.value) {
                        EraseAllAppDataChrome(state, finish = {
                            if (secondDialogFocused.get() && hasFocusedEraseWindow()) {
                                assertFalse(compose.activity.hasWindowFocus())
                                assertTrue(
                                    clearOwnedSensitiveClipboardBeforeStorageClear(
                                        compose.activity.applicationContext,
                                        ::hasFocusedEraseWindow,
                                    ),
                                )
                                requests.incrementAndGet()
                                DeviceEraseResult.Requested
                            } else {
                                deferred.set(true)
                                DeviceEraseResult.AwaitingWindow
                            }
                        })
                    }
                    Dialog(onDismissRequest = {}) {
                        val focused = LocalWindowInfo.current.isWindowFocused
                        SideEffect { firstDialogFocused.set(focused) }
                        Text("First focus fixture")
                    }
                    if (secondDialogOpen.value) {
                        Dialog(onDismissRequest = {}) {
                            val focused = LocalWindowInfo.current.isWindowFocused
                            SideEffect { secondDialogFocused.set(focused) }
                            Text("Second focus fixture")
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { firstDialogFocused.get() }
            compose.runOnIdle {
                assertFalse(compose.activity.hasWindowFocus())
                assertTrue(hasFocusedEraseWindow())
                showEraseChrome.value = true
            }
            compose.waitUntil(5_000) { deferred.get() }
            compose.runOnIdle {
                assertEquals(0, requests.get())
                assertTrue(state.eraseAllFinishing)
                secondDialogOpen.value = true
            }
            compose.waitUntil(5_000) { requests.get() == 1 }
            compose.runOnIdle { assertTrue(state.eraseAllAppData.deviceClearRequested) }
        }

    /** Starts with an isolated, empty native runtime and releases it after each test. */
    private fun withEmptyAccountState(block: suspend (WhiteNoiseAppState) -> Unit) =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val name = "erase-cleanup-${UUID.randomUUID()}"
            val root = File(context.cacheDir, name).apply { mkdirs() }
            val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            MarmotAndroid.initialize(context)

            try {
                LoopbackNostrRelay().use { relay ->
                    val native =
                        Marmot.newWithConfiguration(
                            root.path,
                            listOf(relay.url),
                            MarmotOptions(
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                                deployment = marmotDeploymentWhiteNoise(),
                            ),
                        )
                    val runtime = AppMarmotRuntime(root.path, native)
                    val state =
                        WhiteNoiseAppState(
                            context = context,
                            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                            accountIdHexResolver = { null },
                            accounts = emptyList(),
                            activeAccountRef = null,
                            marmotRuntimeFactory = { runtime },
                            preferences = preferences,
                        )
                    try {
                        state.bootstrap()
                        assertEquals(AppPhase.Onboarding, state.phase)
                        block(state)
                    } finally {
                        state.runtimeListenerTeardownOwner.stopForAccountTeardown()
                        native.shutdownAndClose()
                    }
                }
            } finally {
                context.deleteSharedPreferences(name)
                check(root.deleteRecursively())
            }
        }
}

/** Synthetic relay error in the format returned by the native wipe adapter. */
private fun failedRelayOutcome() =
    EraseAllOutcome(
        accounts =
            listOf(
                ErasedAccount(
                    label = "erase-cleanup-fixture",
                    name = FAILED_ACCOUNT_NAME,
                    erased = true,
                    report =
                        WipeReport(
                            stages =
                                listOf(
                                    WipeStageReport(
                                        WipeStage.DeletingKeyPackages,
                                        completedCount = 0,
                                        failures = listOf(WipeFailureItem(null, RELAY_FAILURE)),
                                    ),
                                ),
                        ),
                ),
            ),
        accountsRemain = false,
    )

private const val FAILED_ACCOUNT_NAME = "Erase cleanup fixture"
private const val RELAY_FAILURE = "Fixture relay refused cleanup"

/** The broker runs these two steps around a force-stop, relaunch and real Finish on a fresh isolated install. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class EraseCleanupColdLaunchFixture {
    /** Seeds the post-wipe checkpoint and Android-owned resources on the reserved fixture package. */
    @Test
    fun preparePendingReport() =
        runBlocking {
            val app = disposableApplication()
            val state = app.appState
            state.bootstrap()
            assertEquals(AppPhase.Onboarding, state.phase)
            assertEquals(false, state.accountsLeftAfterErase())
            assertFalse(state.eraseAllFinishing)

            File(app.cacheDir, FIXTURE_ID).writeText("Synthetic cache")
            val notifications = app.getSystemService(NotificationManager::class.java)!!
            notifications.createNotificationChannel(
                NotificationChannel(FIXTURE_ID, "Erase fixture", NotificationManager.IMPORTANCE_LOW),
            )
            assertNotNull(notifications.getNotificationChannel(FIXTURE_ID))
            val shortcut =
                ShortcutInfoCompat
                    .Builder(app, FIXTURE_ID)
                    .setShortLabel("Erase fixture")
                    .setIntent(Intent(Intent.ACTION_VIEW).setPackage(app.packageName))
                    .build()
            assertTrue(ShortcutManagerCompat.setDynamicShortcuts(app, listOf(shortcut)))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(app).any { it.id == FIXTURE_ID })
            assertTrue(state.markEraseAllFinishing())
            state.savePendingEraseCleanup(failedRelayOutcome())
            assertEquals(failedRelayOutcome(), state.readPendingEraseCleanup())
        }

    /** The actual Android clear removes the marker, cache, notification channel and dynamic shortcut. */
    @Test
    fun confirmDeviceDataWasCleared() =
        runBlocking {
            val app = disposableApplication()
            assertFalse(app.appState.eraseAllFinishing)
            assertNull(app.appState.readPendingEraseCleanup())
            assertFalse(File(app.cacheDir, FIXTURE_ID).exists())
            assertNull(app.getSystemService(NotificationManager::class.java)!!.getNotificationChannel(FIXTURE_ID))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(app).none { it.id == FIXTURE_ID })
        }

    /** Rejects ordinary and retained app installations even when the fixture is selected explicitly. */
    private fun disposableApplication(): WhiteNoiseApplication {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.ipf.whitenoise.android.preview.pr900000")
        return context.applicationContext as WhiteNoiseApplication
    }

    private companion object {
        const val FIXTURE_ID = "erase-cleanup-fixture"
    }
}
