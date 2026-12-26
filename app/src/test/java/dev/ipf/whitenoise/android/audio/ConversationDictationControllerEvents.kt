package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.OTHER_GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Fixture
import java.lang.reflect.Modifier

/** Every event the app, the phone or the provider can report to the controller, for tables that decide about each. */
internal val dictationControllerEvents: Map<String, (Fixture) -> Unit> =
    mapOf(
        "cancel" to { it.controller.cancel() },
        "dismissFailure" to { it.controller.dismissFailure() },
        "onTargetRemoved" to { it.controller.onTargetRemoved(ACCOUNT, GROUP) },
        "onAccountUnavailable" to { it.controller.onAccountUnavailable(ACCOUNT) },
        "onAppLocked" to { it.controller.onAppLocked() },
        "interruptDictation" to { it.controller.interruptDictation("app_locked") },
        "onAppBackgrounded" to { it.controller.onAppBackgrounded() },
        "onAppForegrounded" to { it.controller.onAppForegrounded() },
        "onShellLanded" to { it.controller.onShellLanded(DictationLanding(chat = null)) },
        "onRecoveriesSeen" to { f ->
            val chat = ConversationDictationKey.from(ACCOUNT, GROUP)
            f.controller.onRecoveriesSeen(chat, f.controller.unseenRecoveriesOf(chat))
        },
        "onTaskRemoved" to { it.controller.onTaskRemoved() },
        "interruptForAudioFocusLoss" to { it.controller.interruptForAudioFocusLoss() },
        "onDurableServiceDestroyed" to { f ->
            f.controller.notificationSessionToken?.let(f.controller::onDurableServiceDestroyed)
        },
        "onDurableServiceReady" to { f ->
            f.controller.notificationSessionToken?.let(f.controller::onDurableServiceReady)
        },
        "onDurableServiceStartFailed" to { f ->
            f.controller.notificationSessionToken?.let(f.controller::onDurableServiceStartFailed)
        },
        "onMicrophoneOriginChanged" to { it.controller.onMicrophoneOriginChanged(OTHER_ACCOUNT, OTHER_GROUP) },
        "onMicrophoneBackgrounded" to { it.controller.onMicrophoneBackgrounded() },
        "onMicrophoneHostPaused" to { it.controller.onMicrophoneHostPaused() },
        "onMicrophoneHostResumed" to { it.controller.onMicrophoneHostResumed() },
        "onProviderSelected" to { it.controller.onProviderSelected() },
        "onPermissionResult" to { it.controller.onPermissionResult(granted = false, permanentlyDenied = true) },
        "onPermissionLaunchFailed" to { it.controller.onPermissionLaunchFailed(0L) },
        "onProviderActivityResult" to { it.controller.onProviderActivityResult("late") },
        "onProviderActivityCancelled" to { it.controller.onProviderActivityCancelled() },
        "onProviderActivityLaunchFailed" to { it.controller.onProviderActivityLaunchFailed() },
    )

/** The names of every function that reports an event to the controller, in its class and its topic files. */
internal fun dictationControllerEventNames(): Set<String> {
    val controller = ConversationDictationController::class.java
    val topics =
        conversationDictationControllerFiles().map { it.nameWithoutExtension + "Kt" } + "DictationMicrophoneRecoveryKt"
    val members = controller.declaredMethods.filterNot { Modifier.isPrivate(it.modifiers) }
    val extensions =
        topics
            .mapNotNull { runCatching { Class.forName("${controller.packageName}.$it") }.getOrNull() }
            .flatMap { it.declaredMethods.toList() }
            .filter { it.parameterTypes.firstOrNull() == controller && !Modifier.isPrivate(it.modifiers) }
    // Internal members carry their module name after a dollar sign, and so do generated defaults.
    return (members + extensions)
        .filterNot { it.isSynthetic }
        .map { it.name.substringBefore('$') }
        .filter { it.matches(Regex("(on|interrupt|dismiss)[A-Z].*|cancel")) }
        .toSet()
}

/** The names of every public command of the controller that no event covers: what a control or a card can ask for. */
internal fun dictationControllerCommandNames(): Set<String> =
    ConversationDictationController::class.java.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name }
        .filter { it.returnType == Void.TYPE || it.returnType == Boolean::class.javaPrimitiveType }
        .map { it.name }
        .filterNot { it.matches(Regex("(get|set|is|has|can)[A-Z].*")) }
        .toSet() - dictationControllerEventNames()
