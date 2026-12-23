package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainMotionSource
import dev.ipf.whitenoise.android.propertyInitializerCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards automatic entry-point wiring; repository and worker tests execute timing, policy and cancellation. */
class AppUpdateAdmissionCoverageTest {
    /** Startup and both lifecycle edges must use the shared automatic path, never a prechecked manual fetch. */
    @Test
    fun lifecycleAndStartupUseAutomaticAdmission() {
        val state = source("state/AppState.kt")
        val visibility = state.functionBody("setAppInForeground")
        val foreground = source("state/AppStateForegroundMaintenance.kt").functionBody("scheduleForegroundMaintenance")
        val updates = source("state/AppUpdates.kt")
        val refresh = updates.functionBody("refresh")
        assertTrue("if (force)" in refresh)
        assertTrue("repository.refreshAutomatically()" in refresh)
        assertFalse("shouldCheck(" in refresh)
        assertEquals(1, Regex("repository\\.refresh\\(").findAll(updates).count())
        assertTrue(
            "refresh(force = false, notifyIfNewer = notifyIfNewer)" in updates,
        )
        assertTrue("updates.refresh(force, notifyIfNewer)" in state)
        assertTrue("updates.refreshIfStale(notifyIfNewer)" in state)
        assertTrue("scheduleForegroundMaintenance()" in visibility)
        assertTrue(
            "if (!foreground) notificationScope.launch { refreshAppUpdateIfStale(notifyIfNewer = true) }" in visibility,
        )
        assertTrue("notificationScope.launch { refreshAppUpdateIfStale(notifyIfNewer = false) }" in foreground)
        assertEquals(
            3,
            Regex("notificationScope\\.launch \\{ refreshAppUpdateIfStale\\(").findAll(state + foreground).count(),
        )
    }

    /** Fixture foreground changes must retain the constructor's platform-service opt-out. */
    @Test
    fun fixturePlatformOptOutAlsoDisablesLifecycleUpdateFetches() {
        val state = source("state/AppState.kt")
        val repository = state.propertyInitializerCall("updates")
        assertTrue("selfUpdateEnabled = startPlatformServices && BuildConfig.SELF_UPDATE_ENABLED" in repository)
        val ownerSource = source("state/AppUpdates.kt")
        assertTrue("AppUpdateRepository(" in ownerSource)
        assertTrue("selfUpdateEnabled = selfUpdateEnabled" in ownerSource.propertyInitializerCall("repository"))
        assertTrue("class WhiteNoiseAppState private constructor(" in state)
        assertTrue("constructor(context: Context)" in state)
        assertTrue("internal constructor(" in state)
        assertEquals(
            listOf("true", "false"),
            Regex("startPlatformServices\\s*=\\s*(true|false)\\b")
                .findAll(state)
                .map { it.groupValues[1] }
                .toList(),
        )
    }

    /** WorkManager cannot bypass distribution, network or retry policy by calling explicit refresh. */
    @Test
    fun workerUsesTheSameAutomaticRepositoryBoundary() {
        val worker = source("updates/AppUpdateWorker.kt")
        val work = worker.functionBody("doWork")
        assertTrue("repository.refreshAutomatically()" in work)
        assertFalse("repository.refresh()" in work)
        assertTrue("if (!BuildConfig.SELF_UPDATE_ENABLED) return null" in worker.functionBody("schedule"))
        assertTrue("NetworkType.CONNECTED" in worker.functionBody("schedule"))
    }

    /** Shared admission must surround the only release fetch and read timing inside flight acquisition. */
    @Test
    fun repositoryFetchRequiresSharedAdmission() {
        val repository = source("updates/AppUpdateRepository.kt")
        val admission = repository.functionBody("refreshAdmitted")
        assertTrue("!selfUpdateEnabled" in admission)
        assertTrue("automatic && !automaticNetworkAllowed()" in admission)
        assertTrue("AppUpdateAdmission.run(shouldStart = { !automatic || shouldCheck() })" in admission)
        assertTrue("fetchAndPersist(installedVersion)" in admission)
        assertEquals(1, Regex("fetchLatestRelease\\(").findAll(repository).count())
        assertEquals(1, Regex("fetchAndPersist\\(installedVersion\\)").findAll(repository).count())
    }

    /** The sole user-driven retry remains deliberate and does not silently inherit the automatic cooldown. */
    @Test
    fun settingsCheckNowIsExplicit() {
        val settings = source("ui/settings/SettingsScreen.kt")
        assertTrue("appState.refreshAppUpdate(force = true, notifyIfNewer = false)" in settings)
        assertTrue("refreshAdmitted(installedVersion, automatic = false)" in source("updates/AppUpdateRepository.kt"))
    }

    /** Resolves production source whether Gradle launches the tests from the root or app module. */
    private fun source(path: String): String = mainMotionSource(path)
}
