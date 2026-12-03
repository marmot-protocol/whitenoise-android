package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pins the runtime-reconciliation barrier required after a fresh Amber login. */
class AmberLoginReconciliationCoverageTest {
    /** Accepted interactive checkpoints return to setup before either legacy login or account activation. */
    @Test
    fun interactiveAmberSetupTakesOwnershipBeforeLegacyActivation() {
        val source = identityImportSource().readText()
        val start = source.indexOf("suspend fun loginWithAmber()")
        val end = source.indexOf("private suspend fun loginAmberFallback(", start)
        val body = source.substring(start, end)
        val begin = body.indexOf("beginExternalSignerOnboarding(")
        val mount = body.indexOf("accountSetup.open(snapshot, runtime, epoch)", begin)
        val exit = body.indexOf("return", mount)
        // Legacy login and its signer reconciliation live in the fallback the interactive path returns before.
        val legacy = body.indexOf("loginAmberFallback(", exit)
        assertTrue("interactive setup must be attempted first", begin >= 0 && mount > begin)
        assertTrue("accepted setup must return before legacy login", exit > mount && legacy > exit)
        assertTrue(
            "only MDK's explicit legacy refusal allows fallback",
            body.substring(begin, mount).contains("catch (_: MarmotKitException.OnboardingActionUnavailable)"),
        )
    }

    /** Amber shares imported-identity completion only after its stable signer has been reconciled. */
    @Test
    fun externalSignerIsReconciledBeforeTheAccountIsExposed() {
        val source = identityImportSource().readText()
        val loginStart = source.indexOf("suspend fun loginWithAmber()")
        val nextFunction = source.indexOf("private suspend fun loginAmberFallback(", loginStart)
        require(loginStart >= 0 && nextFunction > loginStart) { "Missing Amber login function" }
        val body = source.substring(loginStart, nextFunction)
        val fallback = source.functionBody("loginAmberFallback")

        val loginIndex = fallback.indexOf("loginExternalSigner(")
        val reconcileIndex = fallback.indexOf("registerExternalSigner(", loginIndex + 1)
        val fallbackCall = body.indexOf("loginAmberFallback(runtime, pubkeyHex")
        val importedActivation =
            body.indexOf("activateImportedIdentity(summary, runtime, epoch, selection)", fallbackCall + 1)
        val imported = source.functionBody("activateImportedIdentity")
        val refreshIndex = imported.indexOf("refreshAccounts()")
        val activateIndex = imported.indexOf("activateAccountSession(", refreshIndex + 1)

        assertTrue("Amber login must create the external-signer account", loginIndex >= 0)
        assertTrue(
            "the stable signer must be re-registered after login and before account refresh",
            reconcileIndex > loginIndex && fallbackCall >= 0 && importedActivation > fallbackCall,
        )
        assertTrue(
            "the reconciled account must not become active before refresh completes",
            refreshIndex >= 0 && activateIndex > refreshIndex,
        )
        assertTrue(
            "the reconciliation must target the new account with its canonical signer key",
            Regex(
                """registerExternalSigner\s*\(\s*summary\.label\s*,\s*amberSigner\.buildSigner\(pubkeyHex\)""",
            ).containsMatchIn(fallback),
        )
    }

    /** Production nsec imports must not turn arbitrary onboarding failures into legacy login attempts. */
    @Test
    fun productionNsecFallbackCatchesOnlyExplicitLegacyRefusal() {
        val source = identityImportSource().readText()
        val start = source.indexOf("private suspend fun beginIdentitySetup(")
        val end = source.indexOf("private suspend fun engineLogin(", start)
        require(start >= 0 && end > start) { "Missing nsec setup boundary" }
        val body = source.substring(start, end)
        val production = body.substring(body.indexOf("return try {"))
        assertTrue(production.contains("accountSetup.begin(nsec, ownsOrigin)"))
        val caughtTypes =
            Regex("catch\\s*\\([^:]+:\\s*([^)]*)\\)")
                .findAll(production)
                .map { it.groupValues[1].trim() }
                .toList()
        assertEquals(listOf("MarmotKitException.OnboardingActionUnavailable"), caughtTypes)
        val fallback = production.substringAfter("catch (_: MarmotKitException.OnboardingActionUnavailable)")
        assertTrue("explicit legacy refusal must leave setup for the old login path", fallback.contains("null"))
    }

    private fun identityImportSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppIdentityImport.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppIdentityImport.kt"),
        ).firstOrNull(File::exists)
            ?: error("Missing AppIdentityImport.kt")
}
