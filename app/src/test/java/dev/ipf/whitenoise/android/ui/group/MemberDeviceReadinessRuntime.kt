package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** Answers only the linked-device question, through the suspend call the app makes. */
internal fun deviceReadinessRuntime(readiness: suspend () -> AccountDevicesReadinessFfi): AppMarmotRuntime {
    val api = MarmotInterface::class.java
    val native =
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "toString" -> "member-readiness-native"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "accountDevicesActivation" -> {
                    @Suppress("UNCHECKED_CAST")
                    val continuation = checkNotNull(args).last() as Continuation<AccountDevicesReadinessFfi>
                    readiness.startCoroutineUninterceptedOrReturn(continuation)
                }
                "npub" -> "npub1" + (args?.firstOrNull() as String)
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface
    return AppMarmotRuntime("member-readiness", native)
}
