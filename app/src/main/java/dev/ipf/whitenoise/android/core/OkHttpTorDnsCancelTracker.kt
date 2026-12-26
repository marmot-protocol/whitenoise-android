package dev.ipf.whitenoise.android.core

import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Tracks active OkHttp calls so [Call.cancel] closes any in-flight Tor DNS socket immediately. */
internal class OkHttpTorDnsCancelTracker : EventListener.Factory {
    private val activeCalls = ConcurrentHashMap<Call, ActiveCallDnsAbort>()
    private val threadCall = ThreadLocal<Call?>()

    /** Holds a single-use socket abort callback for an in-flight call's DNS lookup. */
    private class ActiveCallDnsAbort {
        private val cancelled = AtomicBoolean(false)
        private val abortRef = AtomicReference<(() -> Unit)?>(null)

        /** Registers [abort] or invokes it immediately if the owning call was already cancelled. */
        fun register(abort: (() -> Unit)?) {
            abortRef.set(abort)
            if (cancelled.get()) abort?.invoke()
        }

        /** Marks this call cancelled and runs any registered socket abort callback once. */
        fun cancel() {
            cancelled.set(true)
            abortRef.getAndSet(null)?.invoke()
        }
    }

    /** Associates [abort] with the OkHttp call currently performing DNS on this thread. */
    fun registerForCurrentThread(abort: (() -> Unit)?) {
        threadCall.get()?.let { activeCalls[it]?.register(abort) }
    }

    /** Creates an [EventListener] binding DNS lifecycle and cancellation events to this tracker. */
    override fun create(call: Call): EventListener =
        object : EventListener() {
            /** Records [call] on the DNS thread before OkHttp invokes [AppProxyDns.lookup]. */
            override fun dnsStart(
                call: Call,
                domainName: String,
            ) {
                activeCalls[call] = ActiveCallDnsAbort()
                threadCall.set(call)
                if (call.isCanceled()) activeCalls[call]?.cancel()
            }

            /** Clears DNS tracking when resolution completes for [call]. */
            override fun dnsEnd(
                call: Call,
                domainName: String,
                inetAddressList: List<InetAddress>,
            ) = clearCall(call)

            /** Aborts any active Tor DNS socket as soon as [call] is cancelled. */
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

    /** Removes thread-local and map references for [call]. */
    private fun clearCall(call: Call) {
        if (threadCall.get() === call) threadCall.remove()
        activeCalls.remove(call)
    }
}
