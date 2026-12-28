package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.MarmotInterface
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Creates a [MarmotInterface] proxy that records and throws if identity presentation runs on Main. */
internal fun threadAssertingRuntime(
    syncMainViolations: AtomicInteger = AtomicInteger(),
    onNpub: (String) -> String,
    onAccountIdHex: (String) -> String?,
    onDefaultPseudonym: (String) -> String = { "Quiet Otter" },
): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (val name = method.name.substringBefore('-')) {
            "toString" -> "thread-asserting-marmot"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "npub" -> {
                if (Thread.currentThread() === Looper.getMainLooper().thread) {
                    syncMainViolations.incrementAndGet()
                    throw AssertionError("marmot().npub() called synchronously on Main thread")
                }
                onNpub(args!![0] as String)
            }
            "accountIdHex" -> {
                if (Thread.currentThread() === Looper.getMainLooper().thread) {
                    syncMainViolations.incrementAndGet()
                    throw AssertionError("marmot().accountIdHex() called synchronously on Main thread")
                }
                onAccountIdHex(args!![0] as String)
            }
            "defaultProfilePseudonym" -> {
                if (Thread.currentThread() === Looper.getMainLooper().thread) {
                    syncMainViolations.incrementAndGet()
                    throw AssertionError("defaultProfilePseudonym called synchronously on Main thread")
                }
                onDefaultPseudonym(args!![0] as String)
            }
            else -> error("Unexpected native call: $name")
        }
    } as MarmotInterface
