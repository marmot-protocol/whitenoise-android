package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Firebase must not request an FCM token before an account selects native push (#4081). The manifest
 * keeps Firebase Messaging auto-init off and only the delivery controller turns it on: a sync for accounts
 * already on Push does so right before its token read, and a new Push selection reads its token with it off
 * and turns it on once registration commits. Leaving native push for every account turns it off again.
 * `FcmAutoInitDeliveryTest` drives the same rules through the controller.
 */
@RunWith(RobolectricTestRunner::class)
class FcmAutoInitCoverageTest {
    /** The main manifest declares auto-init exactly once, as `false`. */
    @Test
    fun mainManifestDisablesFirebaseMessagingAutoInit() {
        val values = autoInitMetaDataValues(appModuleFile("src/main/AndroidManifest.xml"))

        assertEquals(listOf("false"), values)
    }

    /** No flavor, build-type or test manifest turns auto-init back on. */
    @Test
    fun noSourceSetManifestReenablesAutoInit() {
        val manifests =
            appModuleFile("src")
                .listFiles()
                .orEmpty()
                .map { File(it, "AndroidManifest.xml") }
                .filter(File::exists)
        assertTrue("expected the main manifest among source sets", manifests.size > 1)

        manifests.forEach { manifest ->
            val values = autoInitMetaDataValues(manifest)
            assertTrue("${manifest.parentFile?.name} must not enable auto-init: $values", values.all { it == "false" })
        }
    }

    /** The merged manifest the app actually ships with keeps auto-init off. */
    @Test
    fun mergedManifestKeepsAutoInitOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val metaData =
            context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData

        assertTrue(metaData?.containsKey(AUTO_INIT_KEY) == true)
        assertFalse(metaData!!.getBoolean(AUTO_INIT_KEY, true))
    }

    /** Only the platform boundary writes auto-init or deletes tokens, and only the sync file reads a token. */
    @Test
    fun firebaseMessagingStateHasOneOwner() {
        val writers = productionSourcesMatching(Regex("""setAutoInitEnabled\s*\(|isAutoInitEnabled\s*="""))
        val deleters = productionSourcesMatching(Regex("""deleteToken\s*\("""))
        val sdkUsers = productionSourcesMatching(Regex("""\bFirebaseMessaging\b"""))

        assertEquals(setOf("NativePushFallbackRuntime.kt"), writers)
        assertEquals(setOf("NativePushFallbackRuntime.kt"), deleters)
        assertEquals(setOf("NativePushFallbackRuntime.kt", "NotificationDeliveryControllerNativePushSync.kt"), sdkUsers)
    }

    /**
     * Fences no behavior test can stage without timing: a sync's on write rechecks admission at the write, no
     * auto-init owner turns it on unfenced, and the commit, the failed-selection settle and the deferred-retry marker
     * read all run under the sync lock, while a delivery-mode change opens under the on write's admission fence.
     */
    @Test
    fun autoInitWritesStayFencedAgainstConcurrentChanges() {
        val decide = appModuleSource(ADMISSION).functionBody("deferOrEnableFcmAutoInitForSync")
        val fencedEnable = "enableFcmAutoInitIfAdmitted { quiet() && operationIsCurrent() } == null"
        assertTrue("a sync admitted when it writes turns auto-init on, or defers", fencedEnable in decide)
        val unfenced = Regex("""applyFcmAutoInit\(enabled = true\)""")
        val stateSources = listOf(SYNC, SELECTION, PUSH_CLEARS, AUTO_INIT, MODE_OWNERSHIP).map(::appModuleSource)
        assertTrue("every on write is fenced", stateSources.none { unfenced.containsMatchIn(it) })
        val autoInit = appModuleSource(AUTO_INIT)
        listOf("commitFcmAutoInitAfterEnable", "settleFcmAutoInitAfterFailedSelection").forEach { name ->
            val body = autoInit.functionBody(name)
            assertTrue("$name runs under the sync lock", body.contains("nativePushSyncMutex.withLock"))
        }
        val admitted = appModuleSource(ADMISSION).functionBody("enableFcmAutoInitIfAdmitted")
        val fenced = admitted.substringAfter("synchronized(fcmAutoInitAdmission) {")
        assertTrue(
            "admission is checked with the SDK write under the fence a new change opens under",
            fenced.indexOf("if (admitted())") in 0 until fenced.indexOf("setFcmAutoInitEnabled(true)"),
        )
        val ownership = appModuleSource(MODE_OWNERSHIP)
        val begin = ownership.functionBody("beginDeliveryModeTransaction")
        assertTrue("a change opens under the on write's admission fence", "synchronized(fcmAutoInitAdmission)" in begin)
        val drain = ownership.functionBody("drainDeferredRegistrationSync")
        val bounded = drain.substringAfter("withTimeoutOrNull(deferredRegistrationDrainTimeoutMs) {", "")
        assertTrue(
            "the marker is read under the sync lock, before the retry",
            "nativePushSyncMutex.withLock" in bounded &&
                bounded.indexOf("nativePushRegistrationSyncPending()") in
                0 until bounded.indexOf("syncNativePushRegistrationIfEnabled()"),
        )
    }

    /**
     * Settling paths no behavior test reaches yet: the off write rechecks the live account list, a cancelled
     * permission pause and a cancelled last change still settle, an unsettled commit fails the selection, an empty
     * account list is left alone, and the last signer's wipe or sign-out drops the token with auto-init.
     */
    @Test
    fun autoInitSettlesOnPathsWithoutABehaviorTest() {
        val sync = appModuleSource(SYNC)
        val autoInit = appModuleSource(AUTO_INIT)
        val unchanged = autoInit.functionBody("disableFcmAutoInitIfUnchanged")
        val liveRecheck = "if (host.nativePushAccountRefs() != readAccountRefs) return true"
        assertTrue("the off write must recheck the live account list", unchanged.contains(liveRecheck))
        assertTrue(
            "a cancelled permission pause settles auto-init",
            sync.functionBody("pauseNotificationDeliveryReconciliation").contains("settlingFcmAutoInitOnCancel {"),
        )
        val select = appModuleSource(SELECTION).functionBody("selectFcmDelivery")
        assertTrue("an unsettled commit fails the selection", "return selected.getOrThrow() && settled" in select)
        assertTrue("only a returned cutover commits auto-init", "if (selected.getOrNull() == true) {" in select)
        val loaded = autoInit.functionBody("disableFcmAutoInitWithoutLoadedNativeDemand")
        assertTrue(loaded.contains("if (accountRefs.isEmpty()) null else disableFcmAutoInitWithoutNativeDemand("))
        assertTrue(
            sync
                .functionBody("syncNativePushRegistrationIfEnabledLocked")
                .contains("if (accountRefs.isEmpty()) return completeSyncWithoutNativePush("),
        )
        val end = appModuleSource(MODE_OWNERSHIP).functionBody("endDeliveryModeTransaction")
        val scheduled = "notificationScope.launch { drainDeferredRegistrationSync() }"
        assertTrue("a cancelled caller schedules the retry", scheduled in end)
        val appState = appModuleSource("$STATE/AppState.kt")
        assertTrue(appState.contains("notificationDelivery.forgetFcmTokenAfterLastAccount()"))
        assertTrue(appState.contains("notificationDelivery.settleFcmAfterSignOut(next, refreshed)"))
    }

    /** Last-account wipe durably invalidates the FCM token and gates every subsequent token read (#5129). */
    @Test
    fun lastAccountWipeInvalidatesFcmTokenBeforeAnyNewTokenRead() {
        val autoInit = appModuleSource(AUTO_INIT)
        val forget = autoInit.functionBody("forgetFcmTokenAfterLastAccount")
        val recordIndex = forget.indexOf("recordPendingFcmTokenDelete()")
        val autoInitOffIndex = forget.indexOf("applyFcmAutoInit(enabled = false)")
        val deleteIndex = forget.indexOf("nativePushFallbackPlatform.deleteFcmToken()")
        val clearIndex = forget.indexOf("clearPendingFcmTokenDelete()")
        assertTrue(
            "forgetFcmTokenAfterLastAccount must record pending delete, disable auto-init, delete, then clear",
            recordIndex in 0 until autoInitOffIndex &&
                autoInitOffIndex in 0 until deleteIndex &&
                deleteIndex in 0 until clearIndex,
        )
        assertTrue(
            "empty-account sign-out must share last-account token invalidation",
            autoInit.functionBody("settleFcmAfterSignOut").contains("forgetFcmTokenAfterLastAccount()"),
        )
        val sync = appModuleSource(SYNC)
        val syncLocked = sync.functionBody("syncNativePushRegistrationForAccountsLocked")
        assertTrue(
            "sync must complete pending FCM token deletion before enabling auto-init",
            syncLocked.indexOf("drainPendingFcmTokenDelete(") in
                0 until syncLocked.indexOf("deferOrEnableFcmAutoInitForSync("),
        )
        val fetch = sync.functionBody("fetchFcmTokenOrNull")
        assertTrue(
            "token fetch must complete pending FCM token deletion before reading from Firebase",
            fetch.indexOf("drainPendingFcmTokenDelete(") in 0 until fetch.indexOf("readFcmTokenFromSdk"),
        )
    }

    /** Wipe journal records FCM deletion intent pre-wipe, reconciles before token reads, and single-flights deletes. */
    @Test
    fun fcmDeleteJournalAndSingleFlightGuardsStayWired() {
        val cleanup = appModuleSource("$STATE/AccountWipePrivateCleanup.kt")
        assertTrue(
            "prepareAccountWipeCleanup must persist fcmTokenDelete before native removal",
            "fcmTokenDelete = fcmTokenDelete" in cleanup.functionBody("prepareAccountWipeCleanup"),
        )
        val finishCleanup = cleanup.functionBody("finishAccountWipeCleanup")
        assertTrue(
            "finishAccountWipeCleanup must hand off pending fcmTokenDelete before finishing journal",
            "pending.fcmTokenDelete" in finishCleanup && "recordPendingFcmTokenDelete()" in finishCleanup,
        )
        val drain = appModuleSource(SYNC).functionBody("drainPendingFcmTokenDelete")
        assertTrue(
            "drainPendingFcmTokenDelete must reconcile wipe journal before checking pending delete",
            drain.indexOf("reconcileWipeJournalFcmDeletes(") in 0 until drain.indexOf("pendingFcmTokenDelete()"),
        )
        assertTrue(
            "drainPendingFcmTokenDelete must mark unreadable records covered only after Firebase confirms deletion",
            "coveredUnreadableRecords = coveredOnDelete" in drain,
        )
        val fcmJournal = appModuleSource("$STATE/AccountWipeFcmDeleteJournal.kt")
        val pendingScan = fcmJournal.functionBody("pendingFcmDeleteJournalState")
        val reconcileScan = fcmJournal.functionBody("reconcilePendingFcmDeleteJournal")
        assertTrue(
            "pendingFcmDeleteJournalState must inspect unreadable records via scan()",
            ".scan()" in pendingScan && "unreadableRecordFingerprints" in pendingScan && ".pending()" !in pendingScan,
        )
        assertTrue(
            "reconcilePendingFcmDeleteJournal must promote unreadable records via scan()",
            ".scan()" in reconcileScan &&
                "unreadableRecordFingerprints" in reconcileScan &&
                ".pending()" !in reconcileScan,
        )
        val runtime = appModuleSource("$STATE/NativePushFallbackRuntime.kt")
        assertTrue(
            "deleteFcmToken must share one in-flight Firebase deletion task per app instance",
            "processFcmTokenDeleter.delete()" in runtime.functionBody("deleteFcmToken") &&
                "SingleFlightFcmTokenDeleter" in runtime,
        )
    }

    /** Reads every `firebase_messaging_auto_init_enabled` value declared under `<application>`. */
    private fun autoInitMetaDataValues(manifest: File): List<String> {
        val document =
            DocumentBuilderFactory
                .newInstance()
                .apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(manifest)
        val metaData = document.getElementsByTagName("meta-data")
        return (0 until metaData.length)
            .map { metaData.item(it) as Element }
            .filter { it.getAttributeNS(ANDROID_NS, "name") == AUTO_INIT_KEY }
            .map { it.getAttributeNS(ANDROID_NS, "value") }
    }

    /** Names the production Kotlin files whose text matches [pattern]. */
    private fun productionSourcesMatching(pattern: Regex): Set<String> =
        appModuleFile("src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && pattern.containsMatchIn(it.readText()) }
            .map { it.name }
            .toSet()

    private companion object {
        const val AUTO_INIT_KEY = "firebase_messaging_auto_init_enabled"
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val SYNC = "$STATE/NotificationDeliveryControllerNativePushSync.kt"
        const val SELECTION = "$STATE/NotificationDeliveryControllerModeSelection.kt"
        const val AUTO_INIT = "$STATE/NotificationDeliveryControllerFcmAutoInit.kt"
        const val PUSH_CLEARS = "$STATE/NotificationDeliveryControllerPushClears.kt"
        const val MODE_OWNERSHIP = "$STATE/NotificationDeliveryControllerModeOwnership.kt"
        const val ADMISSION = "$STATE/NotificationDeliveryControllerFcmAutoInitAdmission.kt"
    }
}
