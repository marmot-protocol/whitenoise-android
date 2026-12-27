package dev.ipf.whitenoise.android.media.sandbox

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivityManager
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue

/** Answers the witness's `kill(pid, 0)`: init and every PID in [alive] exist under another UID, the rest are gone. */
@Implements(Os::class)
object ScriptedKernelShadow {
    private const val INIT_PID = 1
    val alive: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** Reports presence the way the kernel does for another UID, and never delivers a signal. */
    @JvmStatic
    @Implementation
    fun kill(
        pid: Int,
        signal: Int,
    ) {
        check(signal == 0) { "The app may only ask whether a worker exists" }
        throw ErrnoException("kill", if (pid == INIT_PID || pid in alive) OsConstants.EPERM else OsConstants.ESRCH)
    }
}

/** Files the exit record Android keeps for the worker [instance]; by default that of a start it timed out. */
internal fun fileExitRecord(
    context: Context,
    instance: String,
    pid: Int,
    reason: Int = ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    description: String? = "start timeout",
) {
    val record =
        ShadowActivityManager.ApplicationExitInfoBuilder
            .newBuilder()
            .setProcessName("${context.packageName}:media_worker:dev.ipf.whitenoise.Service:$instance")
            .setPid(pid)
            .setReason(reason)
            .setDescription(description)
            .setTimestamp(System.currentTimeMillis())
            .build()
    shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(record)
}

/** Accepts every binding without starting a worker, and leaves it to the test what Android reports about it. */
internal class SilentBindings(
    base: Context,
) : ContextWrapper(base) {
    val bindings = LinkedBlockingQueue<Pair<String, ServiceConnection>>()
    val unbound: MutableList<ServiceConnection> = Collections.synchronizedList(mutableListOf())

    @Volatile var failUnbind = false

    @Volatile var failLookup = false

    /** Keeps this fixture as the context that a lane stores. */
    override fun getApplicationContext(): Context = this

    /** Hands out the real services, except for a refused look at the exit records. */
    override fun getSystemService(name: String): Any? {
        if (failLookup && name == ACTIVITY_SERVICE) throw SecurityException("Synthetic lookup failure")
        return super.getSystemService(name)
    }

    /** Records the binding and reports that Android accepted it. */
    override fun bindIsolatedService(
        service: Intent,
        flags: Int,
        instanceName: String,
        executor: Executor,
        conn: ServiceConnection,
    ): Boolean = bindings.add(instanceName to conn)

    /** Records the unbind, or refuses it when the test asks for that. */
    override fun unbindService(conn: ServiceConnection) {
        check(!failUnbind) { "Synthetic unbind failure" }
        unbound += conn
    }
}
