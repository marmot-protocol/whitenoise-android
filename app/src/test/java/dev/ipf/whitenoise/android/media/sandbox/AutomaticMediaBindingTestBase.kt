package dev.ipf.whitenoise.android.media.sandbox

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Parcel
import android.os.ParcelFileDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Automatic-lane fixture: scripted binder workers, process witnesses, held sources and owner probes. */
internal abstract class AutomaticMediaBindingTestBase {
    /** Require the outstanding request to retain its admission instead of completing a replacement generation. */
    protected fun assertAutomaticRequestHeld(
        transport: IsolatedAutomaticAvTransport,
        file: java.io.File,
        calls: MutableList<AutomaticCall>,
    ) {
        val held = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }
        held.join()
        assertNull(held.result.get())
    }

    /** Inspect the exact automatic owner to ensure every required cleanup flag is acknowledged. */
    protected fun assertAutomaticCleanupAcknowledged(transport: IsolatedAutomaticAvTransport) {
        val type = IsolatedAutomaticAvTransport::class.java
        val lock = type.getDeclaredField("bindingLock").apply { isAccessible = true }.get(transport)
        val worker = type.getDeclaredField("worker").apply { isAccessible = true }
        val resources = type.getDeclaredField("parentResources").apply { isAccessible = true }.get(transport)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        var acknowledged = false
        while (!acknowledged && System.nanoTime() < deadline) {
            acknowledged =
                synchronized(lock) {
                    val selected = checkNotNull(worker.get(transport))

                    /**
                     * Read one lifetime flag from the selected fixture owner without substituting another
                     * generation.
                     */
                    fun flag(name: String) =
                        selected.javaClass
                            .getDeclaredField(name)
                            .apply { isAccessible = true }
                            .getBoolean(selected)
                    flag("unbound") &&
                        !flag("operationActive") &&
                        !flag("retireRpcActive") &&
                        (resources as MediaParentResources).available()
                }
            if (!acknowledged) Thread.sleep(10)
        }
        assertTrue("All cleanup ACKs must precede the unknown-process admission assertions", acknowledged)
    }

    /** Return once no operation owns a worker any longer, which is when the exchange that used it has ended. */
    protected fun awaitExchangeEnded(transport: IsolatedAutomaticAvTransport) {
        val owner =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("bindingLock").apply { isAccessible = true }
        val active =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("operationWorker").apply { isAccessible = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (synchronized(owner.get(transport)) { active.get(transport) != null }) {
            check(System.nanoTime() < deadline) { "The paired exchange never ended" }
            Thread.yield()
        }
    }

    /** Deliver only the first result of a paired request, as the exact scripted worker, and report acceptance. */
    protected fun deliverFirstOfPair(worker: Bound): Boolean {
        val identity =
            org.robolectric.shadows.ShadowBinder.CallingIdentity
                .newBuilder()
                .setUid(worker.remote.identityUid)
                .setPid(worker.remote.identityPid)
                .setUserHandle(android.os.Process.myUserHandle())
                .build()
        val previous =
            org.robolectric.shadows.ShadowBinder
                .setCallingIdentityForCurrentThread(identity)
        return try {
            worker.remote.deliverHeldReply(
                Bundle().apply {
                    putBoolean("isolated", true)
                    putBoolean("success", true)
                    putLong("duration", 1000L)
                },
                synchronous = true,
                transaction = AutomaticAvPairProtocol.FIRST_RESULT,
            )
        } finally {
            org.robolectric.shadows.ShadowBinder
                .setCallingIdentityForCurrentThread(previous)
        }
    }

    /** Run the owner's scheduled process observations until the next worker is bound. */
    protected fun awaitNextBinding(
        context: BindingFixture,
        transport: IsolatedAutomaticAvTransport,
    ): Bound {
        val field =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("callbackThread").apply {
                isAccessible = true
            }

        @Suppress("UNCHECKED_CAST")
        val observer = field.get(transport) as Lazy<HandlerThread>
        repeat(OBSERVATION_ROUNDS) {
            context.poll(OBSERVATION_WAIT_MS)?.let { return it }
            shadowOf(observer.value.looper).idleFor(Duration.ofMillis(AutomaticAvIdentity.POLL_MS))
        }
        return context.next()
    }

    /** Wait within the fixture deadline for the exact owner to satisfy all admission-release predicates. */
    protected fun awaitAutomaticRelease(transport: IsolatedAutomaticAvTransport): Boolean {
        val owner =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("bindingLock").apply {
                isAccessible = true
            }
        val worker = IsolatedAutomaticAvTransport::class.java.getDeclaredField("worker").apply { isAccessible = true }
        val field =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("callbackThread").apply {
                isAccessible = true
            }

        @Suppress("UNCHECKED_CAST")
        val observer = field.get(transport) as Lazy<HandlerThread>
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (synchronized(owner.get(transport)) { worker.get(transport) == null }) return true
            if (observer.isInitialized()) {
                shadowOf(observer.value.looper).idleFor(Duration.ofMillis(AutomaticAvIdentity.HELD_POLL_MS))
            }
            Thread.sleep(10)
        }
        return false
    }

    /**
     * Wait for the exact owner's unbind attempt, then drive every scheduled absence observation on the virtual clock
     * and require the owner to stay held throughout; no real time passes on the held path.
     */
    protected fun assertAutomaticHeldAfterUnbind(
        transport: IsolatedAutomaticAvTransport,
        context: BindingFixture,
    ) {
        val type = IsolatedAutomaticAvTransport::class.java
        val owner = type.getDeclaredField("bindingLock").apply { isAccessible = true }.get(transport)
        val worker = type.getDeclaredField("worker").apply { isAccessible = true }

        val field = type.getDeclaredField("callbackThread").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val observer = field.get(transport) as Lazy<HandlerThread>

        fun observe() {
            if (observer.isInitialized()) {
                shadowOf(observer.value.looper).idleFor(Duration.ofMillis(AutomaticAvIdentity.HELD_POLL_MS))
            }
        }
        repeat(OBSERVATION_ROUNDS) {
            if (context.unbindAttempted(OBSERVATION_WAIT_MS)) {
                repeat(AutomaticAvIdentity.QUICK_POLLS + OBSERVATION_ROUNDS) {
                    assertFalse(
                        "A failed unbind must keep the automatic owner",
                        synchronized(owner) { worker.get(transport) == null },
                    )
                    observe()
                }
                assertFalse(synchronized(owner) { worker.get(transport) == null })
                return
            }
            observe()
        }
        throw AssertionError("The automatic owner was never unbound")
    }

    /** Stop only the fixture observation executor after the assertion has finished. */
    protected fun stopAutomaticObserver(transport: IsolatedAutomaticAvTransport) {
        val field =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("callbackThread").apply {
                isAccessible = true
            }

        @Suppress("UNCHECKED_CAST")
        val observer = field.get(transport) as Lazy<android.os.HandlerThread>
        if (observer.isInitialized()) observer.value.quitSafely()
        val retirementField =
            IsolatedAutomaticAvTransport::class.java.getDeclaredField("retirementThread").apply {
                isAccessible =
                    true
            }

        @Suppress("UNCHECKED_CAST")
        val retirement = retirementField.get(transport) as Lazy<java.util.concurrent.ExecutorService>
        if (retirement.isInitialized()) retirement.value.shutdown()
    }

    /** Simulated kernel identity only; real process/death qualification remains an instrumentation gate. */
    protected fun deliverAutomaticReply(
        worker: Bound,
        success: Boolean,
        processGone: Boolean = true,
        retirementTransport: IsolatedAutomaticAvTransport? = null,
    ) {
        assertTrue(worker.remote.decoded.await(2, TimeUnit.SECONDS))
        val identity =
            org.robolectric.shadows.ShadowBinder.CallingIdentity
                .newBuilder()
                .setUid(worker.remote.identityUid)
                .setPid(worker.remote.identityPid)
                .setUserHandle(android.os.Process.myUserHandle())
                .build()
        val previous =
            org.robolectric.shadows.ShadowBinder
                .setCallingIdentityForCurrentThread(identity)
        try {
            assertTrue(
                worker.remote.deliverHeldReply(
                    Bundle().apply {
                        putBoolean("isolated", true)
                        putBoolean("success", success)
                        putLong("duration", if (success) 1000L else 0L)
                    },
                    synchronous = true,
                ),
            )
        } finally {
            org.robolectric.shadows.ShadowBinder
                .setCallingIdentityForCurrentThread(previous)
        }
        assertTrue(worker.remote.retired.await(2, TimeUnit.SECONDS))
        if (retirementTransport != null) {
            // RETIRE entry precedes its executor's finally; finish that RPC before simulating process death.
            val field =
                IsolatedAutomaticAvTransport::class.java.getDeclaredField("retirementThread").apply {
                    isAccessible = true
                }

            @Suppress("UNCHECKED_CAST")
            val retirement = field.get(retirementTransport) as Lazy<java.util.concurrent.ExecutorService>
            retirement.value.submit {}.get(2, TimeUnit.SECONDS)
        }
        if (processGone) worker.remote.die() else worker.remote.dieBinderOnly()
    }

    /** Run one automatic operation on a fixture thread and retain its result or original failure. */
    protected fun startAutomatic(block: () -> Any?): AutomaticCall {
        val result = AtomicReference<Any?>()
        val failed = AtomicReference<Throwable?>()
        val thread =
            Thread {
                try {
                    result.set(block())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (failure: Throwable) {
                    failed.set(failure)
                }
            }
        return AutomaticCall(thread, result, failed).also { thread.start() }
    }

    protected class AutomaticCall(
        val thread: Thread,
        val result: AtomicReference<Any?>,
        private val failed: AtomicReference<Throwable?>,
    ) {
        /** Join the fixture request and require successful completion before reading its result. */
        fun join() {
            thread.join(2000)
            assertFalse("Automatic media caller must finish", thread.isAlive)
            failed.get()?.let { throw AssertionError("Automatic media fixture failed", it) }
        }

        /** Join the fixture request and return its retained failure rather than inferring an operation result. */
        fun joinFailure(): Throwable {
            thread.join(2000)
            assertFalse("Automatic failure caller must finish", thread.isAlive)
            return checkNotNull(failed.get())
        }

        /** Interrupt and join the exact request so the fixture cannot leak an active caller into the next test. */
        fun interruptAndJoin() {
            thread.interrupt()
            join()
        }
    }

    /**
     * Injects a close-controlled parent resource for two synthetic authorities. Framework ContentResolver
     * rebuilds provider AFDs, so a provider subclass close override is not a client close hook.
     */
    @Implements(ContentResolver::class)
    open class SelectedAssetCloseResolverShadow : ShadowContentResolver() {
        /** Admit only the selected fixture authorities, honor cancellation and forward to that exact provider. */
        @Implementation
        protected fun openAssetFileDescriptor(
            uri: Uri,
            mode: String,
            cancellationSignal: CancellationSignal?,
        ): AssetFileDescriptor? {
            require(uri.scheme == "content" && uri.authority in setOf("held.automatic.close", "failed.automatic.close"))
            cancellationSignal?.throwIfCanceled()
            val provider = checkNotNull(ShadowContentResolver.getProvider(uri))
            return provider.openAssetFile(uri, mode, cancellationSignal)
        }
    }

    /** Ignores cancellation while acquisition is held, then supplies the original selected bytes. */
    protected class HeldSourceProvider(
        private val file: java.io.File,
    ) : ContentProvider() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val closeRelease = CountDownLatch(1)
        var holdClose = false
        var failClose = false
        var openCount = 0

        /** Admit creation of this task-owned provider fixture without initializing unrelated application state. */
        override fun onCreate(): Boolean = true

        /** Return the fixed MIME type used by the selected descriptor fixture. */
        override fun getType(uri: Uri): String = "image/png"

        /** Return only the fixture descriptor whose close behavior is controlled by this test. */
        override fun openAssetFile(
            uri: Uri,
            mode: String,
        ): AssetFileDescriptor {
            openCount++
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            val input = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return object : AssetFileDescriptor(input, 0, file.length()) {
                /**
                 * Apply the scripted selected-descriptor close behavior so admission cannot precede acknowledged
                 * cleanup.
                 */
                override fun close() {
                    if (holdClose) {
                        closeEntered.countDown()
                        check(closeRelease.await(5, TimeUnit.SECONDS))
                    }
                    if (failClose) throw java.io.IOException("Synthetic provider close failure")
                    super.close()
                }
            }
        }

        /** Reject provider queries outside the selected-descriptor fixture contract. */
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        /** Reject provider writes outside the selected-descriptor fixture contract. */
        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        /** Reject provider deletion outside the selected-descriptor fixture contract. */
        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        /** Reject provider updates outside the selected-descriptor fixture contract. */
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    protected class Bound(
        val connection: ServiceConnection,
        val remote: ReplyingBinder,
    )

    protected companion object {
        const val PAIR_BUDGET_LEFT_MS = 300L
        const val HELD_RETRY_MS = 200L
        const val OBSERVATION_ROUNDS = 20
        const val OBSERVATION_WAIT_MS = 50L
    }

    protected class BindingFixture(
        base: Context,
        private val connect: Boolean = true,
        private val reply: Boolean = true,
        private val throwAfterBind: Boolean = false,
        private val failLink: Boolean = false,
        private val beforeBind: () -> Unit = {},
    ) : ContextWrapper(base) {
        var holdIdentity = false
        var kernelErrnoOverride: Int? = null
        var failUnbind = false
        var acceptBind = true
        val bindings = mutableListOf<Bound>()
        val instanceNames = mutableListOf<String>()
        val serviceClasses = mutableListOf<String?>()
        val unbound = mutableListOf<ServiceConnection>()
        val component = ComponentName(base, MediaDecodeService::class.java)
        private val arrivals = LinkedBlockingQueue<Bound>()
        private val unbindAttempts = LinkedBlockingQueue<ServiceConnection>()

        /** Create the scripted UID/PID witness whose kernel-presence observations the test controls. */
        fun processWitness(): KernelProcessWitness =
            KernelProcessWitness { _, signal ->
                check(signal == 0)
                val alive = synchronized(bindings) { bindings.lastOrNull()?.remote?.processAlive }
                val errno =
                    kernelErrnoOverride ?: when (alive) {
                        true -> android.system.OsConstants.EPERM
                        false -> android.system.OsConstants.ESRCH
                        null -> android.system.OsConstants.ENOSYS
                    }
                throw android.system.ErrnoException("kill", errno)
            }

        /** Observe the next admitted binding within the supplied finite timeout. */
        fun poll(timeoutMs: Long): Bound? = arrivals.poll(timeoutMs, TimeUnit.MILLISECONDS)

        /** Report whether an unbind was attempted, waiting at most [timeoutMs] for the next one. */
        fun unbindAttempted(timeoutMs: Long): Boolean = unbindAttempts.poll(timeoutMs, TimeUnit.MILLISECONDS) != null

        /** Require the next admitted binding within the fixture deadline. */
        fun next(): Bound = checkNotNull(arrivals.poll(10, TimeUnit.SECONDS)) { "Binding was not admitted" }

        /** Deliver scripted death to every binding retained by this fixture context. */
        fun dieAll() = bindings.forEach { it.remote.die() }

        /** Record the exact requested instance and service connection before applying the scripted bind outcome. */
        override fun bindIsolatedService(
            service: Intent,
            flags: Int,
            instanceName: String,
            executor: Executor,
            conn: ServiceConnection,
        ): Boolean {
            beforeBind()
            val bound = Bound(conn, ReplyingBinder(reply, failLink, holdIdentity))
            synchronized(bindings) {
                bindings += bound
                instanceNames += instanceName
                serviceClasses += service.component?.className
            }
            if (acceptBind && connect) conn.onServiceConnected(component, bound.remote)
            arrivals.put(bound)
            if (!acceptBind) return false
            if (throwAfterBind) throw IllegalStateException("Binding outcome unknown")
            return true
        }

        /** Return the fixture context so the transport cannot escape into the real application binding path. */
        override fun getApplicationContext(): Context = this

        /** Record or refuse the exact connection release according to the selected fixture scenario. */
        override fun unbindService(conn: ServiceConnection) {
            unbound += conn
            unbindAttempts.offer(conn) // Never interruptible: an unbinding thread keeps its interrupt status.
            if (failUnbind) throw IllegalStateException("Synthetic unbind failure")
        }
    }

    /** Same-UID replies complete IPC but deliberately fail production isolation attestation. */
    protected class ReplyingBinder(
        private val reply: Boolean,
        private val failLink: Boolean,
        private val holdIdentity: Boolean = false,
    ) : Binder() {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()

        @Volatile private var heldReply: Pair<IBinder, Int>? = null

        @Volatile private var heldIdentity: Pair<IBinder, Int>? = null
        var identityUid = android.os.Process.myUid() + 1
        var identityPid = android.os.Process.myPid() + 1
        val identityRequested = CountDownLatch(1)
        val beforeRetire = AtomicReference<(() -> Unit)?>(null)
        val retired = CountDownLatch(1)
        val decoded = CountDownLatch(1)

        @Volatile var requests = 0

        @Volatile var linkCount = 0

        /** Register the selected death recipient unless the fixture deliberately refuses a live endpoint. */
        override fun linkToDeath(
            recipient: IBinder.DeathRecipient,
            flags: Int,
        ) {
            if (failLink) throw android.os.RemoteException("Death registration unavailable")
            synchronized(recipients) { recipients += recipient }
            linkCount += 1
        }

        /** Remove only the supplied fixture death recipient and report whether it was registered. */
        override fun unlinkToDeath(
            recipient: IBinder.DeathRecipient,
            flags: Int,
        ): Boolean = true

        @Volatile var processAlive = true

        /**
         * Signal Binder death while deliberately retaining kernel process presence for the separate witness
         * assertion.
         */
        fun dieBinderOnly() = synchronized(recipients) { recipients.toList() }.forEach { it.binderDied() }

        /** Signal both the scripted Binder death and the matching kernel process disappearance. */
        fun die() {
            processAlive = false
            dieBinderOnly()
        }

        /** Deliver the selected input-free identity callback with explicit Binder transaction flags. */
        fun deliverIdentity(transportFlags: Int = 0x10): Boolean {
            val (callback, request) = checkNotNull(heldIdentity)
            val identity =
                org.robolectric.shadows.ShadowBinder.CallingIdentity
                    .newBuilder()
                    .setUid(identityUid)
                    .setPid(identityPid)
                    .setUserHandle(android.os.Process.myUserHandle())
                    .build()
            val previous =
                org.robolectric.shadows.ShadowBinder
                    .setCallingIdentityForCurrentThread(identity)
            return try {
                val transport =
                    object : IBinder by callback {
                        /**
                         * Carry the scripted Binder call through the exact callback endpoint without a different
                         * caller identity.
                         */
                        override fun transact(
                            code: Int,
                            data: Parcel,
                            reply: Parcel?,
                            flags: Int,
                        ): Boolean = callback.transact(code, data, reply, flags or transportFlags)
                    }
                sendAutomaticAvIdentity(transport, request)
            } finally {
                org.robolectric.shadows.ShadowBinder
                    .setCallingIdentityForCurrentThread(previous)
            }
        }

        /** Deliver the retained reply capability after the test has controlled its account and worker lifetime. */
        fun deliverHeldReply(
            result: Bundle = Bundle(),
            synchronous: Boolean = false,
            transaction: Int = IBinder.FIRST_CALL_TRANSACTION,
        ): Boolean {
            val (callback, id) = checkNotNull(heldReply)
            var accepted: Boolean? = null
            val recording =
                object : IBinder by callback {
                    /**
                     * Carry the scripted Binder call through the exact callback endpoint without a different
                     * caller identity.
                     */
                    override fun transact(
                        code: Int,
                        data: Parcel,
                        reply: Parcel?,
                        flags: Int,
                    ): Boolean = callback.transact(code, data, reply, flags).also { accepted = it }
                }
            sendMediaDecodeReply(recording, id, result, synchronous = synchronous, transaction = transaction)
            return checkNotNull(accepted)
        }

        /** Decode the scripted worker transaction and emit only the reply selected by the fixture scenario. */
        override fun onTransact(
            code: Int,
            data: Parcel,
            reply: Parcel?,
            flags: Int,
        ): Boolean {
            if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            data.enforceInterface("android.os.IMessenger")
            if (data.readInt() != 0) {
                val message = Message.CREATOR.createFromParcel(data)
                if (message.what == AutomaticAvIdentity.MESSAGE && heldIdentity == null) {
                    heldIdentity = message.replyTo.binder to message.arg1
                    identityRequested.countDown()
                    if (!holdIdentity) deliverIdentity()
                }
                if (message.what == MediaDecodePolicy.RETIRE) {
                    beforeRetire.getAndSet(null)?.invoke()
                    retired.countDown()
                }
                if (message.what == MediaDecodePolicy.DECODE) {
                    requests += 1
                    heldReply = message.replyTo.binder to message.arg1
                    decoded.countDown()
                    if (this.reply) sendMediaDecodeReply(message.replyTo.binder, message.arg1, Bundle())
                }
            }
            return true
        }
    }
}
