package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Invariant gate for #4619: every `BiometricPrompt.authenticate` call in production passes a Keystore-backed
 * `CryptoObject`, so a protected action is released by an authenticated cipher rather than by a success callback a
 * hooked process could invoke directly.
 *
 * Framework prompts go through [authenticateWithCipher], whose [CipherBoundAuthenticationCallback] verifies the exact
 * cipher before success is reported. App Lock's AndroidX prompt passes the cipher from `AppUnlockCryptoGate`, and
 * `MainActivityAppUnlockLifecycleCoverageTest` owns its verification order.
 */
class BiometricPromptCryptoObjectCoverageTest {
    /** Every production prompt call passes a CryptoObject; a new call must use authenticateWithCipher or be allow-listed. */
    @Test
    fun everyProductionPromptPassesACryptoObject() {
        val calls = mainSources().flatMap { (path, source) -> authenticateCalls(source).map { path to it } }
        assertTrue("the scan must find the shared framework call and App Lock's call", calls.size >= 2)
        calls.forEach { (path, call) ->
            val reason = ALLOWED_WITHOUT_CRYPTO_OBJECT["$path:$call"]
            if (reason == null && !passesCryptoObject(path, call)) {
                fail("$path calls authenticate$call without a Keystore CryptoObject; use authenticateWithCipher")
            }
        }
    }

    /** The framework call lives only in the shared helper, built from a fresh gate cipher and a verifying callback. */
    @Test
    fun frameworkPromptsShareTheCipherBoundHelper() {
        val frameworkCalls =
            mainSources().flatMap { (path, source) ->
                authenticateCalls(source).filter { arguments(it).size == FRAMEWORK_ARGUMENTS }.map { path }
            }
        assertEquals(listOf(GATE_PATH), frameworkCalls)
        val helper = mainSource(GATE_PATH).functionBody("authenticateWithCipher")
        assertTrue("val cipher = gate.createCipher()" in helper)
        assertTrue("authenticate(BiometricPrompt.CryptoObject(cipher), cancellation, executor, callback(cipher))" in helper)
        assertTrue(
            "the helper must accept only a verifying callback",
            "callback: (expectedCipher: Cipher) -> CipherBoundAuthenticationCallback" in mainSource(GATE_PATH),
        )
    }

    /** Raw key export, protected actions and device linking release only through the cipher-bound callback. */
    @Test
    fun rawKeyExportAndDeviceLinkingBindTheirPromptsToKeystoreCrypto() {
        listOf(
            "ui/settings/RawKeyExportAuthentication.kt" to "PROTECTED_ACTION_CIPHER_GATE",
            "ui/devices/DeviceLinkConsent.kt" to "DEVICE_LINK_CIPHER_GATE",
        ).forEach { (path, gate) ->
            val source = mainSource(path)
            assertTrue("$path must authenticate with $gate", ".authenticateWithCipher($gate," in source)
            assertTrue("$path must release only through the verifying callback", "CipherBoundAuthenticationCallback(" in source)
            assertTrue("$path must not keep an unverified framework callback", "AuthenticationCallback()" !in source)
        }
    }

    /** An invalidated key fails that attempt closed and is replaced, so the next prompt recovers. */
    @Test
    fun invalidatedKeysAreRecreatedAndEveryUseNeedsFreshAuthentication() {
        val gate = mainSource(GATE_PATH)
        val createStart = gate.indexOf("fun createCipher(): Cipher =")
        val createEnd = gate.indexOf("private fun createCipherOnce(")
        assertTrue("createCipher must precede createCipherOnce", createStart in 0 until createEnd)
        val create = gate.substring(createStart, createEnd)
        val recovery = create.indexOf("catch (_: InvalidKeyException)")
        assertTrue("an invalidated key must be replaced", recovery >= 0)
        assertTrue(create.indexOf("keyStore().deleteEntry(keyAlias)") > recovery)
        assertTrue(".setUserAuthenticationRequired(true)" in gate)
        assertTrue(
            "each operation needs a fresh biometric or device-credential authentication",
            Regex("""setUserAuthenticationParameters\(\s*0,\s*KeyProperties\.AUTH_BIOMETRIC_STRONG or KeyProperties\.AUTH_DEVICE_CREDENTIAL,""")
                .containsMatchIn(gate),
        )
        assertTrue("App Lock must share the gate", "AuthenticatedCipherGate(" in mainSource("AppUnlockCryptoGate.kt"))
    }

    private fun passesCryptoObject(
        path: String,
        call: String,
    ): Boolean {
        val arguments = arguments(call)
        return when (arguments.size) {
            FRAMEWORK_ARGUMENTS -> arguments.first().startsWith("BiometricPrompt.CryptoObject(")
            ANDROIDX_ARGUMENTS -> {
                val crypto = arguments[1]
                Regex("""\bval\s+${Regex.escape(crypto)}\s*=\s*[\w.]*createCryptoObject\(\)""")
                    .containsMatchIn(mainSource(path))
            }
            else -> false
        }
    }

    /** The parenthesised argument list of every `authenticate(` call, with comments removed first. */
    private fun authenticateCalls(source: String): List<String> {
        val code = source.lines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
        val text = code.joinToString("\n")
        return Regex("""(?<!fun )\bauthenticate\(""")
            .findAll(text)
            .map { match ->
                text.kotlinBlockFrom(
                    openDelimiter = match.range.last,
                    description = "authenticate call",
                    opening = '(',
                    closing = ')',
                )
            }.toList()
    }

    /** Splits a call's top-level arguments. */
    private fun arguments(call: String): List<String> {
        val inner = call.removePrefix("(").removeSuffix(")")
        val parts = mutableListOf<String>()
        var depth = 0
        var start = 0
        inner.forEachIndexed { index, char ->
            when {
                char in "({[" -> depth++
                char in ")}]" -> depth--
                char == ',' && depth == 0 -> {
                    parts += inner.substring(start, index)
                    start = index + 1
                }
            }
        }
        parts += inner.substring(start)
        return parts.map(String::trim).filter(String::isNotEmpty)
    }

    private fun mainSources(): List<Pair<String, String>> =
        sourceRoot()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(sourceRoot()).invariantSeparatorsPath to it.readText() }
            .toList()

    private fun mainSource(path: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    private fun sourceRoot() = appModuleFile("src/main/java/dev/ipf/whitenoise/android")

    private companion object {
        const val GATE_PATH = "AuthenticatedCipherGate.kt"
        const val FRAMEWORK_ARGUMENTS = 4
        const val ANDROIDX_ARGUMENTS = 2

        /** `path:(arguments)` to the reason a prompt may run without a CryptoObject. Keep empty unless unavoidable. */
        val ALLOWED_WITHOUT_CRYPTO_OBJECT = emptyMap<String, String>()
    }
}
