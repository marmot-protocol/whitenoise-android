package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Looper
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Process-wide [AmberActivityCoordinator] fixture: capturing launcher, main-looper drains and signer setup. */
abstract class AmberCoordinatorTestBase {
    protected val context: Context
        get() = RuntimeEnvironment.getApplication()

    protected lateinit var coordinatorLauncher: androidx.activity.result.ActivityResultLauncher<Intent>
    protected val launched = AtomicReference<Intent>()
    protected val launches = ConcurrentLinkedQueue<Intent>()

    @Before
    fun attachCoordinatorLauncher() {
        AmberActivityCoordinator.resetForTest()
        launched.set(null)
        launches.clear()
        coordinatorLauncher = CapturingLauncher()
        AmberActivityCoordinator.attach(context, coordinatorLauncher)
    }

    @After
    fun detachCoordinatorLauncher() {
        AmberActivityCoordinator.detach(coordinatorLauncher)
        AmberActivityCoordinator.resetForTest()
        Nip55.clearAllSignerPackages(context)
    }

    protected inner class CapturingLauncher : androidx.activity.result.ActivityResultLauncher<Intent>() {
        /** Records the latest intent and ordered launch history for ordinary coordinator assertions. */
        override fun launch(
            input: Intent,
            options: androidx.core.app.ActivityOptionsCompat?,
        ) {
            launched.set(input)
            launches.add(input)
        }

        override fun unregister() = Unit

        override val contract: androidx.activity.result.contract.ActivityResultContract<Intent, *> =
            ActivityResultContracts.StartActivityForResult()
    }

    /** Models Amber's cold `onCreate` path until the fake signer is explicitly ready for `onNewIntent`. */
    protected class LifecycleCountingLauncher : androidx.activity.result.ActivityResultLauncher<Intent>() {
        val launched = ConcurrentLinkedQueue<Intent>()
        var activityReady = false
        var onCreateCount = 0
            private set
        var onNewIntentCount = 0
            private set

        /** Records whether each launch reaches Amber's cold-create or warm-intent lifecycle path. */
        override fun launch(
            input: Intent,
            options: androidx.core.app.ActivityOptionsCompat?,
        ) {
            launched.add(input)
            if (activityReady) {
                onNewIntentCount += 1
            } else {
                onCreateCount += 1
            }
        }

        override fun unregister() = Unit

        override val contract: androidx.activity.result.contract.ActivityResultContract<Intent, *> =
            ActivityResultContracts.StartActivityForResult()
    }

    protected class SlowLauncher(
        private val awaitTimeout: () -> Unit,
    ) : androidx.activity.result.ActivityResultLauncher<Intent>() {
        val launched = ConcurrentLinkedQueue<Intent>()

        override fun launch(
            input: Intent,
            options: androidx.core.app.ActivityOptionsCompat?,
        ) {
            launched.add(input)
            awaitTimeout()
        }

        override fun unregister() = Unit

        override val contract: androidx.activity.result.contract.ActivityResultContract<Intent, *> =
            ActivityResultContracts.StartActivityForResult()
    }

    protected fun awaitRelayLaunch(timeoutMs: Long = 2_000): Intent {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            launched.get()?.let { return it }
            Thread.sleep(5)
        }
        val relayLaunch = launched.get()
        assertNotNull(relayLaunch)
        return relayLaunch!!
    }

    /** Drains main-thread work until a request thread publishes its outcome, instead of guessing a sleep. */
    protected fun awaitOutcome(
        outcome: AtomicReference<AmberActivityCoordinator.Outcome>,
        timeoutMs: Long = 2_000,
    ): AmberActivityCoordinator.Outcome {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            outcome.get()?.let { return it }
            Thread.sleep(5)
        }
        return requireNotNull(outcome.get()) { "No outcome within ${timeoutMs}ms" }
    }

    /**
     * Waits, without draining it, until a worker thread has posted a due task to the paused main looper, so a
     * test can change state between the post and the main-thread run. Fails after [timeoutMs].
     */
    protected fun awaitMainLooperTaskPosted(timeoutMs: Long = 2_000) {
        val looper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (looper.isIdle) {
            check(System.nanoTime() < deadline) { "no main-thread task posted within ${timeoutMs}ms" }
            Thread.yield()
        }
    }

    /** Drains posted main-thread work until the selected launcher has observed [expected] intents. */
    protected fun awaitLaunchCount(
        expected: Int,
        observedLaunches: Collection<Intent> = launches,
        timeoutMs: Long = 2_000,
    ): List<Intent> {
        val deadline = System.currentTimeMillis() + timeoutMs
        var bootstrapWindowAdvanced = false
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (observedLaunches.size >= expected) return observedLaunches.toList()
            if (expected > 1 && observedLaunches.isNotEmpty() && !bootstrapWindowAdvanced) {
                shadowOf(Looper.getMainLooper()).idleFor(
                    Duration.ofMillis(AmberActivityCoordinator.GROUPED_SESSION_BOOTSTRAP_MS + 1),
                )
                bootstrapWindowAdvanced = true
            }
            Thread.sleep(5)
        }
        assertEquals(expected, observedLaunches.size)
        return observedLaunches.toList()
    }

    protected fun registerSignerHandler(
        intent: Intent,
        packageName: String,
        className: String,
    ) {
        val resolveInfo =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = className
                    }
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")),
            resolveInfo,
        )
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(packageName),
            resolveInfo,
        )
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, resolveInfo)
    }

    protected fun installAmber(
        versionName: String,
        certificate: ByteArray = AMBER_CERT,
    ) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = Nip55.AMBER_PACKAGE
                signingInfo = testSigningInfo(certificate)
                this.versionName = versionName
                applicationInfo =
                    ApplicationInfo().apply {
                        packageName = Nip55.AMBER_PACKAGE
                    }
            },
        )
    }

    /** Installs Amber, registers its NIP-55 handler, and pins its signing certificate for grouped tests. */
    protected fun pinGroupedAmber(
        versionName: String = "6.4.0",
        vararg accounts: String = arrayOf("account-a"),
    ) {
        installAmber(versionName)
        registerSignerHandler(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(Nip55.AMBER_PACKAGE),
            Nip55.AMBER_PACKAGE,
            "${Nip55.AMBER_PACKAGE}.SignerActivity",
        )
        accounts.forEach { account ->
            assertTrue(Nip55.saveSignerPackage(context, account, Nip55.AMBER_PACKAGE))
        }
    }

    protected fun groupedCryptoIntent(
        requestId: String,
        currentUser: String,
    ): Intent =
        Nip55.buildCryptoIntent(
            SignerOp.Nip44Encrypt,
            Nip55.AMBER_PACKAGE,
            content = "content-$requestId",
            counterparty = "counterparty",
            currentUser = currentUser,
            id = requestId,
        )

    protected fun assertSignerFacingLoginIntent(
        intent: Intent,
        requestId: String,
    ) {
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse("${Nip55.SCHEME}:"), intent.data)
        assertEquals(SignerOp.GetPublicKey.intentType, intent.getStringExtra(Nip55.EXTRA_TYPE))
        assertEquals(requestId, intent.getStringExtra(Nip55.EXTRA_ID))
        assertTrue(requestId.isNotBlank())
        val requiredFlags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(requiredFlags, intent.flags and requiredFlags)

        val permissions = JSONArray(checkNotNull(intent.getStringExtra(Nip55.EXTRA_PERMISSIONS)))
        val actual =
            buildList {
                repeat(permissions.length()) { index ->
                    val entry = permissions.getJSONObject(index)
                    add(entry.getString("type") to entry.optInt("kind").takeIf { entry.has("kind") })
                }
            }
        val expected = Nip55.LOGIN_PERMISSIONS.map { it.operation.intentType to it.kind }
        assertEquals(expected, actual)
        assertEquals(actual.size, actual.toSet().size)
    }
}
