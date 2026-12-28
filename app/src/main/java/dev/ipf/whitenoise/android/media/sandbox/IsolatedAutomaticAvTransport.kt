package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One automatic A/V worker at a time, retained until parent cleanup and kernel absence. */
@Suppress("TooManyFunctions", "LargeClass") // Keep one lock owner for binding, admission and exact-death retirement.
internal class IsolatedAutomaticAvTransport(
    private val context: Context,
    private val instanceName: String = "automatic_av",
    private val processWitnessFactory: () -> KernelProcessWitness = ::KernelProcessWitness,
    private val refusalClock: () -> Long = SystemClock::elapsedRealtime,
) : MediaDecodeTransport,
    java.io.Closeable {
    private val lane = AutomaticAvLane()
    private val bindingLock = Any()
    private val automaticIds = AtomicInteger()
    private val parentResources = MediaParentResources()
    internal val requests = AutomaticAvRequests(this, parentResources, lane)
    private var epoch = 0L

    @Volatile private var session: Session? = Session(epoch, sourceAccess(), refusalClock)

    @Volatile private var closed = false

    @Volatile private var requestDispatched = false

    @Volatile private var pending: AutomaticAvReply? = null
    private var worker: Worker? = null
    private var operationWorker: Worker? = null
    private val callbackThread = lazy { HandlerThread("media-decoder-ipc").apply { start() } }
    private val callbacks by callbackThread
    private val handler by lazy { Handler(callbacks.looper) }
    private val callbackExecutor = java.util.concurrent.Executor { command -> handler.post(command) }
    private val retirementThread = lazy { Executors.newSingleThreadExecutor() }
    private val retirementExecutor by retirementThread

    /** Account invalidation never discards the process-death witness. */
    internal fun activateSession() = replaceSession(true)

    /** Revoke pending source capabilities while retaining the prior worker until its retirement is proven. */
    internal fun invalidateSession() = replaceSession(false)

    /**
     * Replace only account-scoped source state; worker lifetime and retirement remain with the exact prior
     * generation.
     */
    private fun replaceSession(active: Boolean) {
        val (previous, retiringWorker) =
            synchronized(bindingLock) {
                check(!closed || !active) { "A closed decoder cannot be reactivated" }
                val previous = session
                val retiringWorker = worker
                session = if (active) Session(++epoch, sourceAccess(), refusalClock) else null
                revokePending()
                previous to retiringWorker
            }
        try {
            previous?.sources?.close()
        } finally {
            retiringWorker?.let(::retire)
        }
    }

    /**
     * Wake revoked callers with no result and invalidate their callback capability before another request can
     * publish.
     */
    private fun revokePending(retainFirstResult: Boolean = false) {
        pending?.let {
            it.completed.set(true)
            it.result = null
            if (!retainFirstResult) it.first = null
            it.firstReady.countDown()
            it.ready.countDown()
            it.connected.countDown()
            worker?.takeIf { candidate -> candidate.reply === it }?.identityReady?.countDown()
        }
        pending = null
    }

    /** Register selected descriptor ownership with the automatic lane so cleanup participates in admission release. */
    private fun sourceAccess() = MediaSourceAccess(context, parentResources, onCleanupFinished = ::recheckWorker)

    /** Check the worker held now, whose release may have waited for a source; one still in use is left alone. */
    private fun recheckWorker() = synchronized(bindingLock) { worker }?.let(::disposeAutomatic)

    /** Snapshot the account session before entering the queue or opening a source. */
    internal fun activeSession(): Session? = session

    /** Reject work whose account epoch or transport lifetime no longer matches its admitted ticket. */
    internal fun current(ticket: Operation): Boolean = !closed && session?.epoch == ticket.session.epoch

    /** Create the bounded callback capability tied to one worker, reply id and account epoch. */
    private fun responseCapability(
        selected: Worker,
        reply: AutomaticAvReply,
    ): Messenger =
        Messenger(
            object : android.os.Binder() {
                // Keep identity and final-reply admission with the exact capability.

                /**
                 * Authenticate callback identity and bounded reply layout before publishing any result to the
                 * current caller.
                 */
                @Suppress("ReturnCount", "CyclomaticComplexMethod")
                override fun onTransact(
                    code: Int,
                    data: android.os.Parcel,
                    response: android.os.Parcel?,
                    flags: Int,
                ): Boolean {
                    if (code == AutomaticAvIdentity.CALLBACK) {
                        return acceptIdentity(selected, data, response, flags)
                    }
                    val invalidReply = response == null || flags and IBinder.FLAG_ONEWAY != 0
                    if (invalidReply ||
                        !selected.processWitness.acceptsCaller(
                            android.os.Binder.getCallingUid(),
                            android.os.Binder.getCallingPid(),
                        )
                    ) {
                        return false
                    }

                    val intermediate = code == AutomaticAvPairProtocol.FIRST_RESULT
                    val allowedCode = code == IBinder.FIRST_CALL_TRANSACTION || (intermediate && reply.paired)
                    val bounded = data.dataAvail() <= MediaDecodePolicy.MAX_REPLY_BYTES && !data.hasFileDescriptors()
                    if (!allowedCode || pending !== reply || !bounded) return false
                    val result =
                        try {
                            data.enforceInterface(MEDIA_REPLY_DESCRIPTOR)
                            if (data.readInt() != reply.id) return false
                            readMediaDecodeReply(data).apply { putInt("uid", android.os.Binder.getCallingUid()) }
                        } catch (_: RuntimeException) {
                            null
                        }
                    synchronized(bindingLock) {
                        if (closed || session?.epoch != reply.session.epoch || pending !== reply) return false
                        val expectsFirst = reply.paired && reply.firstReady.count > 0L
                        if (intermediate != expectsFirst) return false
                        receiveReply(reply, intermediate, result)
                    }
                    return true
                }
            },
        )

    /** Hold each validated reply until the last call has ended and the worker's precise lifetime is settled. */
    private fun receiveReply(
        reply: AutomaticAvReply,
        intermediate: Boolean,
        result: Bundle?,
    ) {
        result?.let { receipt ->
            IsolatedMediaDecoder.recordIsolation(receipt)
            IsolatedMediaDecoder.recordAvIsolation(receipt)
        }
        if (intermediate) {
            reply.first = result
            reply.firstReady.countDown()
        } else if (reply.completed.compareAndSet(false, true)) {
            reply.result = result
            pending = null
            reply.ready.countDown()
        }
    }

    /**
     * Calibrate the exact worker PID/UID before input exposure; late identity may aid cleanup but cannot restore
     * admission.
     */
    private fun acceptIdentity(
        selected: Worker,
        data: android.os.Parcel,
        response: android.os.Parcel?,
        flags: Int,
    ): Boolean {
        val accepted =
            try {
                require(response != null && flags and IBinder.FLAG_ONEWAY == 0)
                require(data.dataSize() <= AutomaticAvIdentity.MAX_BYTES && !data.hasFileDescriptors())
                data.enforceInterface(AutomaticAvIdentity.DESCRIPTOR)
                require(
                    data.dataAvail() == Int.SIZE_BYTES && data.readInt() == selected.reply.id && selected.reply.id > 0,
                )
                synchronized(bindingLock) {
                    // Even a late exact callback can identify the retired process for cleanup; it cannot admit input.
                    val exact = worker === selected && selected.linked
                    val calibrated =
                        exact &&
                            selected.processWitness.admit(
                                android.os.Binder.getCallingUid(),
                                android.os.Binder.getCallingPid(),
                            )
                    selected.identityObserved = selected.identityObserved || calibrated
                    val current =
                        !closed &&
                            session?.epoch == selected.reply.session.epoch &&
                            pending === selected.reply &&
                            !selected.retiring
                    calibrated && current
                }
            } catch (_: RuntimeException) {
                false
            }
        selected.identityAccepted = accepted
        selected.identityReady.countDown()
        if (accepted) response?.writeInt(1) else retire(selected)
        return accepted
    }

    /** Bind callbacks to the selected generation so a stale service connection cannot replace a newer owner. */
    private fun connection(selected: Worker): ServiceConnection =
        MediaDecodeReply.serviceConnection(
            // Attach the exact Binder death witness before waking the admitted caller or retiring a late connection.
            onConnected = { service ->
                synchronized(bindingLock) {
                    if (worker !== selected || selected.binder != null) return@serviceConnection
                    selected.binder = service
                    selected.bound = true
                    selected.remote = Messenger(service)
                    try {
                        service.linkToDeath(selected.deathRecipient, 0)
                        selected.linked = true
                    } catch (_: android.os.RemoteException) {
                        // linkToDeath can report an already-dead remote; never infer death from send failure.
                        if (!service.isBinderAlive) {
                            selected.dead.countDown()
                        } else {
                            warnLifetimeHold(selected, "death-registration")
                        }
                        selected.retiring = true
                    } catch (_: RuntimeException) {
                        selected.retiring = true
                        warnLifetimeHold(selected, "death-registration")
                    }
                    if (closed || session?.epoch != selected.reply.session.epoch) selected.retiring = true
                    selected.reply.connected.countDown()
                }
                if (selected.retiring) retire(selected)
                disposeAutomatic(selected)
            },
            // onServiceDisconnected: Revoke the endpoint without treating disconnection as proof that its kernel
            // process disappeared.
            // onBindingDied: Retire the disconnected binding while preserving the process-absence and resource-cleanup
            // requirements.
            // onNullBinding: Handle a null service endpoint through the same exact-generation retirement policy.
            onUnavailable = { disconnected(selected) },
        )

    /** Invalidate the selected reply and initiate retirement without inferring process death from Binder state. */
    private fun disconnected(selected: Worker) {
        synchronized(bindingLock) {
            if (worker !== selected) return
            selected.retiring = true
            if (pending === selected.reply) revokePending(retainFirstResult = true)
            selected.connectionEnded = true
            selected.reply.connected.countDown()
        }
        // A binding notification is not a process-death receipt.
        retire(selected)
    }

    /** Record Binder endpoint death, wake the selected caller and preserve separate kernel-absence observation. */
    private fun died(selected: Worker) {
        synchronized(bindingLock) {
            selected.dead.countDown()
            if (worker === selected && pending === selected.reply) revokePending(retainFirstResult = true)
            selected.reply.ready.countDown()
            selected.reply.connected.countDown()
        }
        disposeAutomatic(selected)
    }

    /** Close the selected automatic source and unbind once, retaining admission until process absence is proven. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One atomic process/unbind/caller retirement decision.
    private fun disposeAutomatic(selected: Worker) {
        val unbind =
            synchronized(bindingLock) {
                if (selected.disposed || !selected.bindComplete || !selected.retiring) return
                // Retiring a not-yet-identified live endpoint must first give it a chance to
                // report its PID. An unknown lifetime still holds the lane after disconnection.
                val unidentifiableEndpoint = selected.binder != null && !selected.linked
                val ended = selected.connectionEnded || selected.dead.count == 0L
                val mayIdentify = selected.bound && !unidentifiableEndpoint && !ended
                val mayUnbind = !mayIdentify || selected.identityObserved
                if (mayUnbind && !selected.unbindStarted) true.also { selected.unbindStarted = true } else false
            }
        if (unbind) {
            handler.post {
                val success =
                    try {
                        context.unbindService(selected.connection)
                        true
                    } catch (_: RuntimeException) {
                        false
                    }
                synchronized(bindingLock) { selected.unbound = success }
                disposeAutomatic(selected)
            }
        }
        val gone = selected.definitiveNoWorker || selected.processWitness.confirmedGone()
        synchronized(bindingLock) {
            val detached = gone && selected.unbound
            if (detached) selected.safeToCopy.countDown()
            val operationIdle = !selected.operationActive && !selected.retireRpcActive
            if (detached && operationIdle && parentResources.available()) {
                if (selected.disposed) return
                selected.disposed = true
                selected.released.countDown()
                if (worker === selected) worker = null
            } else {
                if (!selected.observationScheduled) {
                    selected.observationScheduled = true
                    val delay = AutomaticAvIdentity.automaticObservationDelay(selected.observationPolls++)
                    handler.postDelayed({ observeAgain(selected) }, delay)
                }
                return
            }
        }
        selected.binder?.let { binder -> runCatching { binder.unlinkToDeath(selected.deathRecipient, 0) } }
        if (closed && callbackThread.isInitialized()) callbacks.quitSafely()
        if (closed && retirementThread.isInitialized()) retirementExecutor.shutdown()
    }

    /** Repeat the release check. A start timeout ends the binding only once Android shows the app its record. */
    private fun observeAgain(selected: Worker) {
        val stopped = selected.startTimeout.recorded(selected.processWitness)
        synchronized(bindingLock) {
            selected.observationScheduled = false
            if (stopped) selected.connectionEnded = true
        }
        disposeAutomatic(selected)
    }

    /** This lane accepts only A/V probes and waveforms; still images use their domain-bound transport. */
    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap? = null

    override fun inspect(bytes: ByteArray): ImageInspection? = null

    override fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? = requests.probe(file, edge, poster)

    /** Probe a selected file whose caller has established a conversation or outgoing draft domain. */
    internal fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
        domain: AutomaticAvDomain?,
    ): MediaProbe? = requests.probe(file, edge, poster, domain)

    override fun probeBytes(
        bytes: ByteArray,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? = requests.probeBytes(bytes, edge, poster)

    override fun probeUri(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        edge: Int,
        playbackColors: Boolean,
    ): MediaProbe? = requests.probeUriAt(resolver, uri, 0, edge, playbackColors)

    override fun probeUriAt(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        positionMs: Long,
        edge: Int,
        playbackColors: Boolean,
    ): MediaProbe? = requests.probeUriAt(resolver, uri, positionMs, edge, playbackColors)

    override fun waveform(file: File): FloatArray? = requests.waveform(file)

    /** Decode a voice file that belongs to the caller's established conversation or draft domain. */
    internal fun waveform(
        file: File,
        domain: AutomaticAvDomain?,
    ): FloatArray? =
        if (domain != null) {
            requests.trustedFile(file, domain, MediaDecodeRequest(1, false, MediaDecodePolicy.WAVEFORM))?.waveform
        } else {
            waveform(file)
        }

    /**
     * Admit one automatic operation at a time, in arrival order, with queue wait kept apart from its execution
     * deadline. A named [request] may be claimed by the operation ahead and then never runs [block]. Each one waits
     * for a worker already gone to be released; a retry [afterRetirement] also waits for one that may still be alive.
     * If that takes too long, a [wanted] request goes back to its place in line and any other one gives up.
     * A [wanted] request asks only once, so it waits for the worker ahead like a retry does.
     */
    internal fun <T> serialized(
        selected: Session? = session,
        deadlineMs: Long = MediaDecodePolicy.DEADLINE_MS,
        request: Any? = null,
        wanted: (() -> Boolean)? = null,
        afterRetirement: Boolean = wanted != null,
        block: (Operation) -> T?,
    ): T? {
        if (selected == null || closed) return null
        var output: T? = null
        lane.takeTurns(request, wanted) {
            val ticket = Operation(selected, SystemClock.elapsedRealtime() + deadlineMs)
            try {
                val gone = synchronized(bindingLock) { worker?.safeToCopy?.count == 0L } && parentResources.available()
                val retired = !(afterRetirement || gone) || (current(ticket) && awaitRetirement(ticket))
                if (retired && current(ticket) && parentResources.available()) {
                    output = block(ticket).takeOrDiscard(ticket)
                }
                !retired && current(ticket)
            } finally {
                synchronized(bindingLock) {
                    operationWorker?.operationActive = false
                    operationWorker = null
                }
                recheckWorker() // Its own worker, or an earlier one that waited for this operation's source.
            }
        }
        return output
    }

    /** Hands over a result while its [ticket] is still current, or frees it once the session was replaced. */
    private fun <T> T?.takeOrDiscard(ticket: Operation): T? {
        if (current(ticket)) return this
        (this as? Bitmap)?.recycle()
        (this as? MediaProbe)?.let(::disposeProbe)
        (this as? AutomaticAvFileOutput)?.discard()
        return null
    }

    /** Wait, while time to decode is left, for the worker ahead: its RETIRE call can end after the worker is gone. */
    private fun awaitRetirement(ticket: Operation): Boolean {
        val retiring = synchronized(bindingLock) { worker } ?: return true
        return retiring.released.await(remaining(ticket) - MediaDecodePolicy.RETRY_RESERVE_MS, TimeUnit.MILLISECONDS)
    }

    /** Return the current ticket execution budget; an obsolete account cannot regain time by waiting. */
    internal fun remaining(op: Operation): Long = (op.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    /** Wait only within the current ticket deadline and stop when account invalidation revokes the request. */
    private fun await(
        latch: CountDownLatch,
        ticket: Operation,
        startup: Boolean = false,
    ): Boolean =
        latch.await(remaining(ticket), TimeUnit.MILLISECONDS).also { ready ->
            if (startup && !ready) ticket.startupTimedOut = true
        }

    /** Preserve source-specific refusal tracking for the single-input callers. */
    internal fun exchange(
        ticket: Operation,
        input: ParcelFileDescriptor,
        output: SharedMemory,
        request: MediaDecodeRequest,
    ): Bundle? =
        exchange(ticket, AutomaticAvInput(input, output, request))?.single()?.let {
            ticket.workerRefused = it.refused
            it.bundle
        }

    /**
     * Expose inputs only after authenticated worker identity and return replies only after the exact worker
     * has exited and unbound. The caller must have matched any second input to the first input's trust domain.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    internal fun exchange(
        ticket: Operation,
        first: AutomaticAvInput,
        second: AutomaticAvInput? = null,
    ): List<AutomaticAvResult>? {
        requestDispatched = false
        val id = automaticIds.updateAndGet { if (it == Int.MAX_VALUE) 1 else it + 1 }
        val reply = AutomaticAvReply(id, ticket.session, paired = second != null)
        val selected = reserveWorker(reply, ticket) ?: return null
        try {
            if (!connect(selected, ticket)) return null
            val target = admittedTarget(selected, ticket, dispatch = false) ?: return null
            identify(selected, target)
            if (!await(selected.identityReady, ticket, startup = true)) return null
            if (!selected.identityAccepted || !current(ticket)) return null
            // Only the calibrated READY permits selected-descriptor admission.
            if (admittedTarget(selected, ticket) == null) return null
            target.send(
                Message.obtain().apply {
                    what = MediaDecodePolicy.DECODE
                    arg1 = reply.id
                    replyTo = selected.capability
                    data =
                        first.bundle(context).apply {
                            if (second != null) putBundle(AutomaticAvPairProtocol.SECOND_INPUT, second.bundle(context))
                        }
                },
            )
            if (reply.paired) {
                awaitPair(reply, ticket)
            } else if (!await(reply.ready, ticket)) {
                return null
            }
            ticket.firstReplied = reply.first != null
            retire(selected)
            if (!await(selected.safeToCopy, ticket) || !current(ticket)) return null
            return if (reply.paired) {
                listOf(validatedReply(reply.first), validatedReply(reply.result))
            } else {
                reply.result?.let { listOf(validatedReply(it)) }
            }
        } finally {
            synchronized(bindingLock) { if (pending === reply) revokePending() }
            retire(selected)
            disposeAutomatic(selected)
        }
    }

    /** Reserve time for confirmed retirement inside the existing execution budget. */
    private fun awaitPair(
        reply: AutomaticAvReply,
        ticket: Operation,
    ) {
        if (!await(reply.firstReady, ticket)) return
        val remainingWork = (remaining(ticket) - MediaDecodePolicy.PAIR_RETIREMENT_RESERVE_MS).coerceAtLeast(0L)
        reply.ready.await(remainingWork, TimeUnit.MILLISECONDS)
    }

    /** Attribute a well-formed worker refusal only to its own source. */
    private fun validatedReply(result: Bundle?): AutomaticAvResult =
        AutomaticAvResult(
            // Require both a successful reply and the expected isolated-worker identity before consuming output.
            result?.takeIf { MediaDecodeReply.validIsolation(it, requireSuccess = true) },
            // Reject a reply attributed to the privileged caller rather than the selected isolated UID.
            result != null && MediaDecodeReply.validIsolation(result) && !result.getBoolean("success"),
            responded = result != null,
        )

    /** Reserve the single automatic worker for the current operation without replacing a retiring generation. */
    private fun reserveWorker(
        reply: AutomaticAvReply,
        ticket: Operation,
    ): Worker? =
        synchronized(bindingLock) {
            if (!current(ticket)) {
                null
            } else {
                val occupied = worker != null || remaining(ticket) == 0L
                if (occupied || !parentResources.healthy()) {
                    null
                } else {
                    Worker(reply).also {
                        it.connection = connection(it)
                        worker = it
                        operationWorker = it
                        pending = reply
                    }
                }
            }
        }

    /** Return the endpoint only while the same admitted operation still owns its current worker. */
    private fun admittedTarget(
        selected: Worker,
        ticket: Operation,
        dispatch: Boolean = true,
    ): Messenger? =
        synchronized(bindingLock) {
            val matching = current(ticket) && worker === selected
            val usable = selected.linked && !selected.retiring && parentResources.healthy()
            if (!matching || !usable) return@synchronized null
            if (remaining(ticket) == 0L) {
                ticket.startupTimedOut = true
                null
            } else {
                // Descriptor admission linearizes before a concurrent reset.
                if (dispatch) requestDispatched = true
                selected.remote
            }
        }

    /** The same input-free reply capability identifies a worker during admission or retirement. */
    private fun identify(
        selected: Worker,
        target: Messenger,
    ) {
        target.send(
            Message.obtain().apply {
                what = AutomaticAvIdentity.MESSAGE
                arg1 = selected.reply.id
                replyTo = selected.capability
            },
        )
    }

    /** Send bounded retirement for the exact worker while retaining cleanup and process-absence evidence. */
    private fun retire(selected: Worker) {
        val target =
            synchronized(bindingLock) {
                selected.retiring = true
                if (selected.retireSent || selected.dead.count == 0L) {
                    null
                } else {
                    selected.remote?.also {
                        selected.retireSent = true
                        selected.retireRpcActive = true
                    }
                }
            }
        if (target != null) {
            try {
                retirementExecutor.execute {
                    try {
                        if (!selected.identityObserved) runCatching { identify(selected, target) }
                        runCatching { target.send(Message.obtain().apply { what = MediaDecodePolicy.RETIRE }) }
                    } finally {
                        synchronized(bindingLock) { selected.retireRpcActive = false }
                        disposeAutomatic(selected)
                    }
                }
            } catch (_: RuntimeException) {
                synchronized(bindingLock) { selected.retireRpcActive = false }
            }
        }
        // AMS unbinding and process observation never queue behind a hostile endpoint transaction.
        disposeAutomatic(selected)
    }

    /** One input-free diagnostic per held worker; this never supplies a death witness. */
    private fun warnLifetimeHold(
        selected: Worker,
        reason: String,
    ) {
        val first =
            synchronized(bindingLock) {
                if (selected.holdReported) false else true.also { selected.holdReported = true }
            }
        if (first) android.util.Log.w("MediaDecode", "Worker lifetime unresolved: $reason")
    }

    /** Expose the current dispatch flag to lifetime fixtures without changing transport state. */
    internal fun isRequestDispatchedForTest(): Boolean {
        check(dev.ipf.whitenoise.android.BuildConfig.DEBUG)
        return requestDispatched && pending != null
    }

    /**
     * Distinguish definite framework refusal from uncertain binding outcomes before admitting or retaining the
     * worker.
     */
    @Suppress("ReturnCount") // Current, late and unsuccessful binding paths have distinct ownership outcomes.
    private fun connect(selected: Worker, ticket: Operation): Boolean {
        val accepted =
            try {
                context.bindIsolatedService(
                    Intent(context, MediaAvDecodeService::class.java),
                    Context.BIND_AUTO_CREATE,
                    selected.startTimeout.instance,
                    callbackExecutor,
                    selected.connection,
                )
            } catch (_: RuntimeException) {
                // A throwing bind has no authenticated lifetime outcome; retain the generation.
                synchronized(bindingLock) {
                    selected.bindComplete = true
                    selected.retiring = true
                }
                warnLifetimeHold(selected, "bind-outcome")
                return false
            }
        val bound =
            synchronized(bindingLock) {
                selected.bindComplete = true
                selected.bound = selected.bound || accepted
                if (!selected.bound) {
                    selected.definitiveNoWorker = true
                    selected.retiring = true
                    selected.dead.countDown() // Framework definitively refused this binding.
                }
                selected.bound
            }
        disposeAutomatic(selected)
        if (!bound || !await(selected.reply.connected, ticket, startup = true)) return false
        return synchronized(bindingLock) {
            val matching = current(ticket) && worker === selected
            val usable = selected.linked && !selected.retiring
            matching && usable
        }
    }

    /** Retire the transport and its current account sources without discarding an unresolved worker witness. */
    override fun close() {
        synchronized(bindingLock) { closed = true }
        invalidateSession()
        if (synchronized(bindingLock) { worker == null }) {
            if (callbackThread.isInitialized()) callbacks.quitSafely()
            if (retirementThread.isInitialized()) retirementExecutor.shutdown()
        }
    }

    companion object {
        private val bindingSequence = AtomicInteger()
    }

    internal class Session(
        val epoch: Long,
        val sources: MediaSourceAccess,
        refusalClock: () -> Long,
    ) {
        val mediaRefusals = MediaRefusalCache(refusalClock)
    }

    internal class Operation(
        val session: Session,
        var deadline: Long,
        var workerRefused: Boolean = false,
        var firstReplied: Boolean = false,
        var startupTimedOut: Boolean = false,
    )

    private inner class Worker(
        val reply: AutomaticAvReply,
    ) {
        lateinit var connection: ServiceConnection
        var binder: IBinder? = null
        var remote: Messenger? = null
        var linked = false
        var bound = false
        var bindComplete = false
        var connectionEnded = false
        var retiring = false
        var retireSent = false
        var disposed = false
        var holdReported = false
        val processWitness = processWitnessFactory()
        val startTimeout = WorkerStartTimeout(context, instanceName, bindingSequence.incrementAndGet())
        val identityReady = CountDownLatch(1)
        val capability = responseCapability(this, reply)

        @Volatile var identityObserved = false

        @Volatile var identityAccepted = false
        val safeToCopy = CountDownLatch(1)
        val released = CountDownLatch(1)
        var definitiveNoWorker = false
        var unbindStarted = false
        var unbound = false
        var observationScheduled = false
        var observationPolls = 0
        var operationActive = true
        var retireRpcActive = false
        val dead = CountDownLatch(1)
        val deathRecipient = IBinder.DeathRecipient { died(this) }
    }
}
