package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RuntimeNetworkClassFfi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class NativeAttachmentPermissionsTest {
    /** Run lease ordering tests against a validated network unless a test supplies its own state. */
    private fun AttachmentAutomaticPermissionFfi.online() = NativeFetchPlan(this, RuntimeNetworkClassFfi.UNMETERED)

    /** Duplicate effective callbacks must not revoke the native lease; real identity/input changes still do. */
    @Test
    fun networkCallbacksReuseOnlyCurrentSuccessfulOrApplyingInputs() =
        runTest {
            val permissions = NativeAttachmentPermissions()
            var begins = 0
            var sets = 0
            var accept = true
            val engine =
                nativeBoundary { method, _ ->
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation-${++begins}"
                        "setRuntimeNetworkClass" -> {
                            sets += 1
                            accept
                        }
                        else -> error(method)
                    }
                }
            val runtime = Any()
            val snapshot =
                AttachmentPermissionNetworkSnapshot(
                    1L,
                    setOf(2L),
                    true,
                    true,
                    setOf(MediaAutoDownloadNetwork.WiFi),
                )
            val allow = AttachmentAutomaticPermissionFfi(true, true, true, true)

            suspend fun apply(
                input: AttachmentPermissionNetworkSnapshot = snapshot,
                owner: Any = runtime,
            ) {
                val next = permissions.beginNetworkRefresh(input, setOf("a"), owner) ?: return
                permissions.update(next, owner, engine, listOf("a")) { allow.online() }
                permissions.endRefresh(next)
            }
            val seed = requireNotNull(permissions.beginNetworkRefresh(snapshot, setOf("a"), runtime))
            assertEquals(null, permissions.beginNetworkRefresh(snapshot, setOf("a"), runtime))
            permissions.update(seed, runtime, engine, listOf("a")) { allow.online() }
            permissions.endRefresh(seed)
            apply()
            assertEquals(1, begins)
            assertEquals(1, sets)
            apply(snapshot.copy(defaultNetworkHandle = 3L))
            apply(snapshot.copy(validatedNetworkHandles = setOf(4L)))
            apply(snapshot.copy(hasValidatedInternet = false))
            apply(snapshot.copy(hasActiveNetwork = false))
            apply(snapshot.copy(networkTypes = setOf(MediaAutoDownloadNetwork.Metered)))
            assertEquals(6, begins)

            // Settings invalidation cannot reuse a previous network-only approval.
            permissions.invalidate(runtime)
            apply()
            assertEquals(7, begins)
            // Equal inputs under a different runtime still require native synchronization.
            apply(owner = Any())
            assertEquals(8, begins)
            // A failed apply is not an equivalence cache hit on the next identical callback.
            permissions.invalidate(runtime)
            accept = false
            apply()
            accept = true
            apply()
            assertEquals(10, begins)
            assertEquals(10, sets)
            apply()
            assertEquals(10, begins)
            // A changed signed-in account set must revoke even with the same platform inputs.
            val changed = requireNotNull(permissions.beginNetworkRefresh(snapshot, setOf("a", "b"), runtime))
            permissions.update(changed, runtime, engine, listOf("a", "b")) { allow.online() }
            permissions.endRefresh(changed)
            assertEquals(12, begins)
            assertEquals(null, permissions.beginNetworkRefresh(snapshot, setOf("b", "a"), runtime))
        }

    /** A late stale success cannot make a previously equivalent snapshot reusable. */
    @Test
    fun staleNetworkApplyCannotSuppressTheNextCallback() =
        runTest {
            val permissions = NativeAttachmentPermissions()
            val runtime = Any()
            val snapshot = AttachmentPermissionNetworkSnapshot(1L, setOf(2L), true, true, emptySet())
            var sets = 0
            val engine =
                nativeBoundary { method, _ ->
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation"
                        "setRuntimeNetworkClass" -> {
                            sets += 1
                            true
                        }
                        else -> error(method)
                    }
                }
            val first = requireNotNull(permissions.beginNetworkRefresh(snapshot, setOf("a"), runtime))
            permissions.update(first, runtime, engine, listOf("a")) {
                permissions.invalidate(runtime)
                AttachmentAutomaticPermissionFfi(true, true, true, true).online()
            }
            permissions.endRefresh(first)
            assertEquals(0, sets)
            assertTrue(requireNotNull(permissions.beginNetworkRefresh(snapshot, setOf("a"), runtime)) > first)
        }

    /** One account's differing live tuple permanently invalidates reuse for the entire revision. */
    @Test
    fun evaluationMismatchCannotBeReboundByALaterAccount() =
        runTest {
            val owner = NativeAttachmentPermissions()
            val runtime = Any()
            val physical = mutableSetOf(2L)
            val types = mutableSetOf(MediaAutoDownloadNetwork.WiFi)
            val supplied = AttachmentPermissionNetworkSnapshot(1L, physical, true, true, types)
            val original = supplied.copy(validatedNetworkHandles = setOf(2L), networkTypes = types.toSet())
            val revision = requireNotNull(owner.beginNetworkRefresh(supplied, setOf("a", "b"), runtime))
            physical += 3L
            types.clear()
            assertEquals(null, owner.beginNetworkRefresh(original, setOf("a", "b"), runtime))
            owner.noteNetworkEvaluation(revision, runtime, original.copy(hasValidatedInternet = false))
            owner.noteNetworkEvaluation(revision, runtime, original)
            val engine =
                nativeBoundary { method, _ ->
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation"
                        "setRuntimeNetworkClass" -> true
                        else -> error(method)
                    }
                }
            owner.update(revision, runtime, engine, listOf("a", "b")) {
                AttachmentAutomaticPermissionFfi(true, true, true, true).online()
            }
            owner.endRefresh(revision)
            assertTrue(requireNotNull(owner.beginNetworkRefresh(original, setOf("a", "b"), runtime)) > revision)
        }

    /** Every media type is denied before validated connectivity or during user pause. */
    @Test
    fun permissionRespectsValidationPauseAndMostRestrictiveNetwork() {
        val wifi = setOf(MediaAutoDownloadNetwork.WiFi)
        val matrix = MediaAutoDownloadMatrix.DEFAULT
        val denied = AttachmentAutomaticPermissionFfi(false, false, false, false)
        assertEquals(denied, matrix.nativePermission(wifi, validated = false, paused = false))
        assertEquals(denied, matrix.nativePermission(wifi, validated = true, paused = true))
        assertEquals(denied, matrix.nativePermission(emptySet(), validated = true, paused = false))
        val imagesOnly =
            MediaAutoDownloadMatrix(emptySet()).withToggle(
                MediaAutoDownloadType.Image,
                MediaAutoDownloadNetwork.WiFi,
                true,
            )
        val permission = imagesOnly.nativePermission(wifi, validated = true, paused = false)
        assertTrue(permission.images)
        assertFalse(permission.audio || permission.videos || permission.files)
        assertEquals(denied, imagesOnly.nativePermission(wifi + MediaAutoDownloadNetwork.Metered, true, false))
    }

    /** Waiting work releases only after its account's approval applies for the latest host revision. */
    @Test
    fun appliedApprovalReleasesOnlyItsAccountForTheLatestRevision() =
        runTest {
            val owner = NativeAttachmentPermissions()
            var grant = true
            val engine =
                nativeBoundary { method, _ ->
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation"
                        "setRuntimeNetworkClass" -> grant
                        else -> error(method)
                    }
                }
            val allow = AttachmentAutomaticPermissionFfi(true, true, true, true)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { owner.awaitApplied("a") }
            assertFalse(waiting.isCompleted)
            owner.update(owner.invalidate(engine), engine, engine, listOf("b")) { allow.online() }
            yield()
            assertFalse("another account's approval released the wait", waiting.isCompleted)
            grant = false
            owner.update(owner.invalidate(engine), engine, engine, listOf("a")) { allow.online() }
            yield()
            assertFalse("a refused grant released the wait", waiting.isCompleted)
            grant = true
            val granted = owner.invalidate(engine)
            owner.update(granted, engine, engine, listOf("a")) { allow.online() }
            assertEquals(granted, waiting.await())
            assertEquals(granted, owner.appliedRevision("a"))
            assertEquals(null, owner.appliedRevision("b"))
            owner.invalidate(engine)
            assertEquals("a revoked approval still reported as applied", null, owner.appliedRevision("a"))
            val reopened = async(start = CoroutineStart.UNDISPATCHED) { owner.awaitApplied("a") }
            assertFalse("a newer host revision kept the old approval", reopened.isCompleted)
            reopened.cancel()
        }

    /** An applied denial for a type does not release a wait for that type; a later approval that allows it does. */
    @Test
    fun appliedDenialDoesNotReleaseAWaitForTheDeniedType() =
        runTest {
            val owner = NativeAttachmentPermissions()
            val engine =
                nativeBoundary { method, _ ->
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation"
                        "setRuntimeNetworkClass" -> true
                        else -> error(method)
                    }
                }
            val imagesOnly = AttachmentAutomaticPermissionFfi(true, false, false, false)
            val denied = owner.invalidate(engine)
            owner.update(denied, engine, engine, listOf("a")) { imagesOnly.online() }
            val video = async(start = CoroutineStart.UNDISPATCHED) { owner.awaitApplied("a") { it.videos } }
            yield()
            assertFalse("an approval denying video released a video wait", video.isCompleted)
            assertEquals(denied, owner.awaitApplied("a") { it.allows(MediaAutoDownloadType.Image) })
            val everything = AttachmentAutomaticPermissionFfi(true, true, true, true)
            val granted = owner.invalidate(engine)
            owner.update(granted, engine, engine, listOf("a")) { everything.online() }
            assertEquals(granted, video.await())
        }

    /** A newer host event invalidates old evaluation without minting another native generation. */
    @Test
    fun staleEvaluationCannotRestorePermission() =
        runTest {
            val owner = NativeAttachmentPermissions()
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, _ ->
                    calls += method
                    when (method) {
                        "beginNetworkClassUpdate" -> "generation"
                        else -> error("stale evaluation must not grant: $method")
                    }
                }
            owner.update(owner.invalidate(engine), engine, engine, listOf("account")) {
                owner.invalidate(engine)
                AttachmentAutomaticPermissionFfi(true, true, true, true).online()
            }
            assertEquals(listOf("beginNetworkClassUpdate"), calls)
        }

    /** A rejected single-use generation is discarded rather than retried by an obsolete callback. */
    @Test
    fun falseGrantIsNotReminted() =
        runTest {
            val owner = NativeAttachmentPermissions()
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, args ->
                    calls += method
                    when (method) {
                        "beginNetworkClassUpdate" -> "captured"
                        "setRuntimeNetworkClass" -> {
                            assertEquals("captured", args[1])
                            false
                        }
                        else -> error(method)
                    }
                }
            owner.update(owner.invalidate(engine), engine, engine, listOf("account", "account")) {
                AttachmentAutomaticPermissionFfi(false, false, false, false).online()
            }
            assertEquals(listOf("beginNetworkClassUpdate", "setRuntimeNetworkClass"), calls)
        }

    /** One unavailable account neither strands healthy accounts revoked nor suppresses a retry. */
    @Test
    fun accountFailureIsIsolatedAndReturnedForRetry() =
        runTest {
            val owner = NativeAttachmentPermissions()
            val calls = mutableListOf<String>()
            var firstFailure = true
            val engine =
                nativeBoundary { method, args ->
                    val account = args.firstOrNull() as? String
                    calls += "$method:$account"
                    when (method) {
                        "beginNetworkClassUpdate" -> {
                            if (account == "broken" && firstFailure) {
                                firstFailure = false
                                throw IllegalStateException("temporarily unavailable")
                            }
                            "generation-$account"
                        }
                        "setRuntimeNetworkClass" -> true
                        else -> error(method)
                    }
                }
            val revision = owner.invalidate(engine)
            val failed =
                owner.update(revision, engine, engine, listOf("broken", "healthy")) {
                    AttachmentAutomaticPermissionFfi(true, false, false, false).online()
                }
            assertEquals(setOf("broken"), failed)
            assertTrue("setRuntimeNetworkClass:healthy" in calls)
            val retryFailed =
                owner.update(revision, engine, engine, failed.toList()) {
                    AttachmentAutomaticPermissionFfi(true, false, false, false).online()
                }
            assertTrue(retryFailed.isEmpty())
            assertTrue("setRuntimeNetworkClass:broken" in calls)
        }

    /** A replacement runtime invalidates evaluation even when host inputs retain the same values. */
    @Test
    fun replacementRuntimeCannotReceiveAStaleGrant() =
        runTest {
            val permissions = NativeAttachmentPermissions()
            val calls = mutableListOf<String>()
            val original =
                nativeBoundary { method, _ ->
                    calls += method
                    when (method) {
                        "beginNetworkClassUpdate" -> "old-generation"
                        else -> error("replacement must fence this call: $method")
                    }
                }
            val replacement = nativeBoundary { method, _ -> error("unexpected replacement call: $method") }
            val revision = permissions.invalidate(original)
            permissions.update(revision, original, original, listOf("account")) {
                permissions.invalidate(replacement)
                AttachmentAutomaticPermissionFfi(true, true, true, true).online()
            }
            assertEquals(listOf("beginNetworkClassUpdate"), calls)
            assertFalse(permissions.isCurrent(revision, original))
        }

    /** System Battery Saver / metered Data Saver revokes automatic permissions and busts network refresh dedupe. */
    @Test
    fun systemSaverRevokesNativePermissionAndStartsFreshNetworkRefresh() {
        val granted =
            MediaAutoDownloadMatrix.DEFAULT.nativePermission(
                networkTypes = setOf(MediaAutoDownloadNetwork.WiFi),
                validated = true,
                paused = false,
                systemSaverRestricted = false,
            )
        assertTrue(granted.images && granted.audio && granted.videos)
        val restricted =
            MediaAutoDownloadMatrix.DEFAULT.nativePermission(
                networkTypes = setOf(MediaAutoDownloadNetwork.WiFi),
                validated = true,
                paused = false,
                systemSaverRestricted = true,
            )
        assertEquals(AttachmentAutomaticPermissionFfi(false, false, false, false), restricted)

        val owner = Any()
        val permissions = NativeAttachmentPermissions()
        val baseSnapshot =
            AttachmentPermissionNetworkSnapshot(
                defaultNetworkHandle = 1L,
                validatedNetworkHandles = setOf(1L),
                hasActiveNetwork = true,
                hasValidatedInternet = true,
                networkTypes = setOf(MediaAutoDownloadNetwork.WiFi),
                systemSaverRestricted = false,
            )
        val firstRevision = permissions.beginNetworkRefresh(baseSnapshot, setOf("acct"), owner)
        assertTrue(firstRevision != null)
        assertEquals(null, permissions.beginNetworkRefresh(baseSnapshot, setOf("acct"), owner))
        val restrictedRevision =
            permissions.beginNetworkRefresh(baseSnapshot.copy(systemSaverRestricted = true), setOf("acct"), owner)
        assertTrue(restrictedRevision != null && restrictedRevision != firstRevision)
    }
}

/** Dispatches only explicitly scripted binding calls, with no native runtime or unsafe fake constructor. */
internal fun nativeBoundary(
    fetchPolicy: NativeFetchPolicyFixture = NativeFetchPolicyFixture(),
    handler: (String, Array<out Any?>) -> Any?,
): MarmotInterface {
    val type = MarmotInterface::class.java
    return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
        when (val name = method.name.substringBefore('-')) {
            "automaticFetchPolicy" -> fetchPolicy.policy
            "setAutomaticFetchPolicy" -> {
                fetchPolicy.policy = args!![1] as dev.ipf.marmotkit.AutomaticFetchPolicyFfi
            }
            else -> handler(name, args.orEmpty())
        }
    } as MarmotInterface
}
