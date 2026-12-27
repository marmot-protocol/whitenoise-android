package dev.ipf.whitenoise.android.core

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks active OkHttp HTTP calls so [Call.cancel] aborts any in-flight policy lease wait or Tor DNS socket.
 *
 * OkHttp 5 replaces [EventListener] with [EventListener.NONE] on `newWebSocket`, so WebSocket Tor DNS lookups
 * rely on the bounded 10-second socket deadline rather than [EventListener.canceled].
 */
internal class OkHttpTorDnsCancelTracker : EventListener.Factory {
    private val activeCalls = ConcurrentHashMap<Call, ActiveCallDnsAbort>()
    private val threadCall = ThreadLocal<Call?>()

    /** Holds a single-use abort callback for an in-flight call's proxy selection or DNS lookup. */
    private class ActiveCallDnsAbort {
        private val cancelled = AtomicBoolean(false)
        private val abortRef = AtomicReference<(() -> Unit)?>(null)

        /** Registers [abort] or invokes it immediately if the owning call was already cancelled. */
        fun register(abort: (() -> Unit)?) {
            abortRef.set(abort)
            if (cancelled.get() && abort != null) abortRef.getAndSet(null)?.invoke()
        }

        /** Marks this call cancelled and runs any registered abort callback once. */
        fun cancel() {
            cancelled.set(true)
            abortRef.getAndSet(null)?.invoke()
        }
    }

    /** Associates [abort] with the OkHttp call currently selecting a proxy or performing DNS on this thread. */
    fun registerForCurrentThread(abort: (() -> Unit)?) {
        threadCall.get()?.let { activeCalls[it]?.register(abort) }
    }

    /** Creates an [EventListener] binding proxy-select, DNS, and cancellation events to this tracker. */
    override fun create(call: Call): EventListener =
        object : EventListener() {
            /** Records [call] on the caller thread before OkHttp invokes [AppNetworkProxySelector.select]. */
            override fun proxySelectStart(
                call: Call,
                url: HttpUrl,
            ) = bindCall(call)

            /** Clears thread binding after proxy selection completes for [call]. */
            override fun proxySelectEnd(
                call: Call,
                url: HttpUrl,
                proxies: List<Proxy>,
            ) = unbindThread(call)

            /** Records [call] on the DNS thread before OkHttp invokes [AppProxyDns.lookup]. */
            override fun dnsStart(
                call: Call,
                domainName: String,
            ) = bindCall(call)

            /** Clears thread binding when DNS resolution completes for [call]. */
            override fun dnsEnd(
                call: Call,
                domainName: String,
                inetAddressList: List<InetAddress>,
            ) = unbindThread(call)

            /** Aborts any active lease wait or Tor DNS socket as soon as [call] is cancelled. */
            override fun canceled(call: Call) {
                activeCalls[call]?.cancel()
            }

            /** Releases tracking when [call] finishes normally. */
            override fun callEnd(call: Call) = clearCall(call)

            /** Releases tracking when [call] terminates with an I/O error. */
            override fun callFailed(
                call: Call,
                ioe: IOException,
            ) = clearCall(call)
        }

    /** Binds [call] to the current thread and triggers abort immediately if already cancelled. */
    private fun bindCall(call: Call) {
        val state = activeCalls.computeIfAbsent(call) { ActiveCallDnsAbort() }
        threadCall.set(call)
        if (call.isCanceled()) state.cancel()
    }

    /** Removes the thread-local reference without discarding call cancellation state. */
    private fun unbindThread(call: Call) {
        if (threadCall.get() === call) threadCall.remove()
    }

    /** Removes thread-local and map references for [call]. */
    private fun clearCall(call: Call) {
        unbindThread(call)
        activeCalls.remove(call)
    }
}
