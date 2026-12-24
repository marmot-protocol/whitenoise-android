package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.marmotkit.SignOutOutcomeFfi
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * Lets a test run the real `signOutActiveAccount` on this state. The added runtime answers what a plain sign-out asks,
 * passes every other call to the runtime already installed, and then lists the active account as signed out.
 * [duringSignOut] runs inside the native sign-out call; a failure it throws fails that call.
 */
internal fun WhiteNoiseAppState.installSignOutRuntime(duringSignOut: () -> Unit = {}) {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
    val existing = (field.get(this) as AppMarmotRuntime?)?.marmot
    val listed = accounts.toList()
    val active = listed.single { it.label == activeAccountRef }
    var signedOut = false
    val runtime =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            proxy,
            method,
            arguments,
            ->
            when (method.name) {
                "signOut" ->
                    failingAsNative(arguments) {
                        duringSignOut()
                        signedOut = true
                        SignOutOutcomeFfi(1u, emptyList(), LocalCleanupReportFfi(completed = true, reason = null))
                    }
                "listAccounts" ->
                    listed.map { if (signedOut && it.label == active.label) it.copy(signedOut = true) else it }
                "toString" -> "SignOutTestRuntime"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else ->
                    fixedAnswer(method.name, active)
                        ?: failingAsNative(arguments) { existing.answer(method, arguments) }
            }
        } as MarmotInterface
    field.set(this, AppMarmotRuntime(rootPath = "test", marmot = runtime))
}

/** What a plain sign-out of [active] is told by the native calls whose answer never changes, or null for the others. */
private fun fixedAnswer(
    method: String,
    active: AccountSummaryFfi,
): Any? =
    when (method) {
        "setNativePushEnabled", "notificationSettings" ->
            NotificationSettingsFfi(active.label, active.accountIdHex, true, false)
        "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
        "setRelayTelemetryRuntimeConfig" -> Unit
        "accountUnreadSummary", "chatList" -> emptyList<Any>()
        else -> null
    }

/** Passes a call on to the runtime that was installed before, with the failure it throws itself. */
private fun MarmotInterface?.answer(
    method: Method,
    arguments: Array<Any?>?,
): Any? {
    this ?: throw UnsupportedOperationException("Unexpected native method: ${method.name}")
    return try {
        method.invoke(this, *arguments.orEmpty())
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    }
}

/** Runs [call], and delivers its failure through the continuation when the native method suspends. */
@Suppress("UNCHECKED_CAST")
private fun failingAsNative(
    arguments: Array<Any?>?,
    call: () -> Any?,
): Any? {
    val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: return call()
    return runCatching(call).getOrElse { failure ->
        continuation.resumeWithException(failure)
        COROUTINE_SUSPENDED
    }
}
