package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.marmotkit.PushRegistrationShareOutcomeFfi
import dev.ipf.marmotkit.PushRegistrationShareStatusFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Shared setup and fixtures for the two-transport delivery-mode settlement tests. */
internal abstract class NotificationDeliveryModeTestBase {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    protected val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    @Before
    fun resetDeliveryState() {
        BackgroundConnectionPreferences.setEnabledDurably(context, false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun stopTestService() {
        NotificationStreamForegroundService.stop(context)
    }

    protected fun fcmFixture(
        platform: RecordingNativePushFallbackPlatform,
        onUpsert: (String) -> Unit = {},
    ) = fixture(
        platform = platform,
        nativeEnabled = false,
        accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
        onUpsert = onUpsert,
        fcmAvailable = true,
    )

    protected fun fixture(
        platform: NativePushFallbackPlatform,
        nativeEnabled: Boolean,
        initialLocalEnabled: Boolean = true,
        accounts: List<AccountSummaryFfi> = listOf(account(ACCOUNT_A)),
        onUpsert: (String) -> Unit = {},
        fcmAvailable: Boolean = false,
        fcmTokenReader: suspend () -> String? = { "test-token" },
        onSetNative: ((String, Boolean) -> NotificationSettingsFfi)? = null,
        onClear: ((String) -> PushRegistrationShareOutcomeFfi)? = null,
        onNotificationSettings: ((String) -> NotificationSettingsFfi)? = null,
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = accounts,
        initialNotificationSettings = settings(ACCOUNT_A, nativeEnabled, localEnabled = initialLocalEnabled),
        nativePushFallbackPlatform = platform,
        onUpsertPushRegistration = onUpsert,
        onSetNativePushEnabled = onSetNative,
        onClearPushRegistration = onClear,
        onNotificationSettings = onNotificationSettings,
        pushServerConfigProvider = { CONFIG },
        fcmTokenReader = fcmTokenReader,
        nativePushCapabilityResolver = {
            if (fcmAvailable) NativePushCapability.Available else NativePushCapability.MissingPushServerConfiguration
        },
    )

    /** Pumps the main looper while waiting for the fixture to publish a real service start request. */
    protected suspend fun awaitStart(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
    ) {
        fixture.runWithMainLooperPumping {
            withTimeout(10_000L) { platform.awaitFirstStart() }
        }
    }

    /** Replays the existing runtime-publication fence without deleting any account data. */
    protected fun replaceRuntimeOwner(appState: WhiteNoiseAppState) {
        val state =
            DestructiveAccountWipeRuntimeState(
                activeAccountRef = appState.activeAccountRef,
                activeConversationAccountRef = null,
                activeConversationGroupIdHex = null,
                runtimeGeneration = appState.runtimeGeneration + 1,
            )
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
            .apply { isAccessible = true }
            .invoke(appState, state)
    }

    /** Reads the delivery intent generation so the race test waits for actual supersession. */
    @Suppress("MaxLineLength")
    protected fun notificationDeliveryModeGeneration(appState: WhiteNoiseAppState): Long = appState.notificationDelivery.notificationDeliveryModeIntent.capture()

    /** Builds a running local-signing account summary for the given ref. */
    protected fun account(ref: String) = AccountSummaryFfi(ref, "$ref-id", true, false, false, true, false)

    protected fun settings(
        ref: String,
        nativeEnabled: Boolean,
        localEnabled: Boolean = true,
    ) = NotificationSettingsFfi(ref, "$ref-id", localEnabled, nativeEnabled)

    /** Successful zero-group cleanup result for held registration-clear boundaries. */
    protected fun completedPushRegistrationClear() =
        PushRegistrationShareOutcomeFfi(
            status = PushRegistrationShareStatusFfi.COMPLETE,
            attemptedGroups = 0u,
            succeededGroups = 0u,
            failedGroups = 0u,
            pendingGroups = 0u,
        )

    protected companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val CONFIG = PushServerConfig("0".repeat(64), null)
    }
}
