package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.RuntimeNetworkClassFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeFetchPlanTest {
    private val wifi =
        AttachmentPermissionNetworkSnapshot(1L, setOf(1L), true, true, setOf(MediaAutoDownloadNetwork.WiFi))
    private val matrix = MediaAutoDownloadMatrix.DEFAULT

    /** A validated network can release held avatars even when attachment downloads are disabled. */
    @Test
    fun publishesNetworkAfterCategoriesAndPreservesNativeTrust() =
        runTest {
            val fixture = NativeFetchPolicyFixture()
            val stored = fixture.policy.copy(senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
            fixture.policy = stored
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary(fixture) { method, args ->
                    calls += method
                    when (method) {
                        "beginNetworkClassUpdate" -> "lease"
                        "setRuntimeNetworkClass" -> {
                            assertEquals("lease", args[1])
                            assertEquals(RuntimeNetworkClassFfi.UNMETERED, args[2])
                            assertEquals(AutoFetchNetworkRuleFfi.NEVER, fixture.policy.images)
                            true
                        }
                        else -> error(method)
                    }
                }
            val permissions = NativeAttachmentPermissions()
            permissions.update(permissions.invalidate(engine), engine, engine, listOf("viewer")) {
                wifi.fetchPlan(MediaAutoDownloadMatrix(emptySet()), paused = false)
            }
            assertEquals(listOf("beginNetworkClassUpdate", "setRuntimeNetworkClass"), calls)
            assertEquals(stored.senderAudience, fixture.policy.senderAudience)
            assertEquals(stored.hostPolicy, fixture.policy.hostPolicy)
            assertEquals(stored.remoteAvatars, fixture.policy.remoteAvatars)
        }

    /** A queued saver update during native policy I/O must leave the earlier generation revoked. */
    @Test
    fun rechecksBeforePublishingALease() =
        runTest {
            var evaluations = 0
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, _ ->
                    calls += method
                    "lease"
                }
            val permissions = NativeAttachmentPermissions()
            val retry =
                permissions.update(permissions.invalidate(engine), engine, engine, listOf("viewer")) {
                    wifi.fetchPlan(matrix, paused = evaluations++ > 0)
                }
            assertEquals(setOf("viewer"), retry)
            assertEquals(listOf("beginNetworkClassUpdate"), calls)
        }

    /** An attachment pause on Wi-Fi still lets MDK apply its own rule to visible avatars. */
    @Test
    fun lowDataModePausesOnlyAttachmentsAndRestoresPreferencesOnResume() =
        runTest {
            val fixture = NativeFetchPolicyFixture()
            val engine = nativeBoundary(fixture) { method, _ -> error(method) }
            val saved = fixture.policy.copy(remoteAvatars = AutoFetchNetworkRuleFfi.UNMETERED_ONLY)
            fixture.policy = saved
            val paused = wifi.fetchPlan(matrix, paused = true)
            paused.prepare(engine, "viewer")
            assertEquals(RuntimeNetworkClassFfi.UNMETERED, paused.network)
            assertEquals(
                saved.copy(
                    images = AutoFetchNetworkRuleFfi.NEVER,
                    videos = AutoFetchNetworkRuleFfi.NEVER,
                    audio = AutoFetchNetworkRuleFfi.NEVER,
                    files = AutoFetchNetworkRuleFfi.NEVER,
                ),
                fixture.policy,
            )
            val resumed = wifi.fetchPlan(matrix, paused = false)
            resumed.prepare(engine, "viewer")
            assertEquals(resumed.permission, fixture.applied(resumed.network))
            assertEquals(saved.remoteAvatars, fixture.policy.remoteAvatars)
        }

    /** A user pause must neither invent connectivity nor override Android's restrictions. */
    @Test
    fun classifiesNetworkAndTemporaryRestrictions() {
        val metered = wifi.copy(networkTypes = wifi.networkTypes + MediaAutoDownloadNetwork.Metered)
        val offline = wifi.copy(hasValidatedInternet = false)
        val unknown = wifi.copy(networkTypes = emptySet())
        val restricted = wifi.copy(systemSaverRestricted = true)
        assertEquals(RuntimeNetworkClassFfi.METERED, metered.fetchPlan(matrix, false).network)
        assertEquals(RuntimeNetworkClassFfi.OFFLINE, offline.fetchPlan(matrix, false).network)
        assertEquals(RuntimeNetworkClassFfi.UNKNOWN, unknown.fetchPlan(matrix, false).network)
        assertEquals(RuntimeNetworkClassFfi.RESTRICTED, restricted.fetchPlan(matrix, false).network)
        assertEquals(RuntimeNetworkClassFfi.METERED, metered.fetchPlan(matrix, true).network)
        assertEquals(RuntimeNetworkClassFfi.OFFLINE, offline.fetchPlan(matrix, true).network)
        assertEquals(RuntimeNetworkClassFfi.UNKNOWN, unknown.fetchPlan(matrix, true).network)
        assertEquals(RuntimeNetworkClassFfi.RESTRICTED, restricted.fetchPlan(matrix, true).network)
    }
}
