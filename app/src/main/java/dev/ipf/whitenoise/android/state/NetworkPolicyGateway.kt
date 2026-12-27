package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkPolicySaveFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.marmotkit.checkNetworkPolicy
import dev.ipf.marmotkit.loadNetworkPolicy
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.networkStatus
import dev.ipf.marmotkit.setNetworkPolicy
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.updates.recordNetworkRouteChosen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal const val ORBOT_PACKAGE_NAME = "org.torproject.android"
internal const val ORBOT_DOWNLOAD_URL = "https://orbot.app"

/** Host boundary for reading, saving, testing and restarting MDK's installation network policy. */
internal interface NetworkPolicyGateway {
    /** Reads the policy currently installed in this process, or null before any policy is installed. */
    suspend fun installedStatus(): NetworkStatusFfi?

    /** Reads the saved policy from disk, or null when no saved policy exists yet. */
    suspend fun loadSavedPolicy(): NetworkStatusFfi?

    /** Saves [policy] durably and returns whether it took effect immediately or awaits restart. */
    suspend fun savePolicy(policy: NetworkPolicyFfi): NetworkPolicySaveFfi

    /** Probes [policy] without saving or changing the active process route. */
    suspend fun checkPolicy(policy: NetworkPolicyFfi): NetworkCheckOutcomeFfi

    /** Returns true when Orbot is installed and launchable on this device. */
    suspend fun isOrbotInstalled(): Boolean

    /** Opens Orbot if installed; returns false when the launch intent is unavailable. */
    fun openOrbot(): Boolean

    /** Opens Orbot's official download page in a browser; returns false if no handler exists. */
    fun openOrbotDownload(): Boolean

    /** Returns true when this process already recorded a pending restart for a saved policy change. */
    fun isRestartPending(): Boolean = false

    /** Shuts down services and MDK, relaunches the app task, and exits; returns false if unavailable. */
    suspend fun restartProcess(): Boolean
}

private val processRestartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Production [NetworkPolicyGateway] backed by MDK UniFFI and Android package/process APIs. */
@Suppress("LongParameterList")
internal class AndroidNetworkPolicyGateway(
    context: Context,
    private val marmotOrNull: () -> MarmotInterface?,
    private val shutdownRuntime: suspend () -> Unit,
    private val exitProcess: () -> Unit = { Runtime.getRuntime().exit(0) },
    private val restartScope: CoroutineScope = processRestartScope,
    private val stopSyncService: () -> Unit = {
        runCatching {
            val app = context.applicationContext
            app.stopService(Intent(app, NotificationStreamForegroundService::class.java))
        }
    },
    private val hasLaunchComponent: () -> Boolean = {
        val app = context.applicationContext
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.component != null
    },
    private val relaunchAppTask: () -> Boolean = {
        runCatching {
            val app = context.applicationContext
            val component = app.packageManager.getLaunchIntentForPackage(app.packageName)?.component
            if (component != null) {
                val restartIntent =
                    Intent
                        .makeRestartActivityTask(component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                app.startActivity(restartIntent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    },
) : NetworkPolicyGateway {
    private val appContext: Context = context.applicationContext
    private val rootDir: File = File(appContext.filesDir, MarmotClient.ROOT_DIRECTORY)
    private val restartStarted = AtomicBoolean(false)

    /** Returns true when a saved policy change (including credential rotation) awaits process restart. */
    override fun isRestartPending(): Boolean = AppNetworkPolicy.restartPending

    /** Reads the currently installed process network policy via MDK. */
    override suspend fun installedStatus(): NetworkStatusFfi? =
        withContext(Dispatchers.IO) {
            MarmotAndroid.initialize(appContext)
            networkStatus()
        }

    /** Reads the saved network policy from the active client or the storage root. */
    override suspend fun loadSavedPolicy(): NetworkStatusFfi? =
        withContext(Dispatchers.IO) {
            val client = marmotOrNull()
            if (client != null) {
                client.loadNetworkPolicy()
            } else {
                MarmotAndroid.initialize(appContext)
                if (!rootDir.exists()) null else loadNetworkPolicy(rootDir.absolutePath)
            }
        }

    /** Saves [policy] durably via MDK and invalidates the Android transport route cache. */
    override suspend fun savePolicy(policy: NetworkPolicyFfi): NetworkPolicySaveFfi =
        withContext(Dispatchers.IO) {
            val client = marmotOrNull()
            val outcome =
                if (client != null) {
                    client.setNetworkPolicy(policy)
                } else {
                    rootDir.mkdirs()
                    MarmotAndroid.initialize(appContext)
                    setNetworkPolicy(
                        rootPath = rootDir.absolutePath,
                        keychainService = marmotDeploymentWhiteNoise().keychainService,
                        policy = policy,
                    )
                }
            AppNetworkPolicy.invalidateCache()
            AppNetworkPolicy.restartPending = outcome == NetworkPolicySaveFfi.SAVED_FOR_RESTART
            recordNetworkRouteChosen(appContext)
            outcome
        }

    /** Probes [policy] via MDK without modifying the active or saved policy. */
    override suspend fun checkPolicy(policy: NetworkPolicyFfi): NetworkCheckOutcomeFfi =
        withContext(Dispatchers.IO) {
            MarmotAndroid.initialize(appContext)
            checkNetworkPolicy(policy)
        }

    /** Checks Android PackageManager off-main to detect whether Orbot is installed. */
    override suspend fun isOrbotInstalled(): Boolean =
        withContext(Dispatchers.IO) {
            val pm = appContext.packageManager
            pm.getLaunchIntentForPackage(ORBOT_PACKAGE_NAME) != null ||
                runCatching { pm.getPackageInfo(ORBOT_PACKAGE_NAME, 0) }.isSuccess
        }

    /** Launches Orbot in a new task when installed. */
    override fun openOrbot(): Boolean {
        val intent =
            appContext.packageManager
                .getLaunchIntentForPackage(ORBOT_PACKAGE_NAME)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: return false
        return runCatching { appContext.startActivity(intent) }.isSuccess
    }

    /** Opens Orbot's download page in a browsable external viewer. */
    override fun openOrbotDownload(): Boolean {
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(ORBOT_DOWNLOAD_URL))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { appContext.startActivity(intent) }.isSuccess
    }

    /** Stops sync, closes MDK, relaunches the app task, and exits on a process-owned scope. */
    @Suppress("TooGenericExceptionCaught")
    override suspend fun restartProcess(): Boolean {
        if (!hasLaunchComponent()) return false
        if (!restartStarted.compareAndSet(false, true)) return true
        val job =
            restartScope.launch {
                stopSyncService()
                try {
                    shutdownRuntime()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    // Proceed to relaunch even if runtime teardown already closed or failed.
                }
                relaunchAppTask()
                exitProcess()
            }
        job.join()
        return true
    }
}

/** Creates the production [NetworkPolicyGateway] bound to [appState] and [context]. */
internal fun networkPolicyGateway(
    context: Context,
    appState: WhiteNoiseAppState,
): NetworkPolicyGateway =
    AndroidNetworkPolicyGateway(
        context = context,
        marmotOrNull = appState::marmotOrNull,
        shutdownRuntime = { appState.shutdownRuntimeForProcessRestart() },
    )

/** Stops foreground sync and closes the native runtime cleanly before a network-policy process restart. */
private suspend fun WhiteNoiseAppState.shutdownRuntimeForProcessRestart() {
    val marmot = marmotOrNull() ?: return
    runtimeMirrors.groupSync.events.close()
    notificationDelivery.notificationDeliveryModeMutex.withLock {
        notificationDelivery.nativePushSyncMutex.withLock {
            withContext(Dispatchers.IO) { marmot.shutdownAndClose() }
        }
    }
}

/**
 * Resets a broken saved network policy to direct mode without touching Android Keystore credentials,
 * allowing recovery from a fail-closed startup without wiping local accounts.
 */
internal suspend fun resetSavedNetworkPolicyToDirect(context: Context): Result<Unit> =
    withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val rootDir = File(app.filesDir, MarmotClient.ROOT_DIRECTORY)
            rootDir.mkdirs()
            MarmotAndroid.initialize(app)
            setNetworkPolicy(
                rootPath = rootDir.absolutePath,
                keychainService = marmotDeploymentWhiteNoise().keychainService,
                policy =
                    NetworkPolicyFfi(
                        mode = NetworkModeFfi.OFF,
                        proxyEndpoint = "",
                        username = "",
                        password = "",
                        torEgress = false,
                    ),
            )
            AppNetworkPolicy.invalidateCache()
            recordNetworkRouteChosen(app)
        }
    }
