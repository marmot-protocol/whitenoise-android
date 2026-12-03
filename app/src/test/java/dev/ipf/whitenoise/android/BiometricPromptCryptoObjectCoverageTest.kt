package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * `MainActivityAppUnlockLifecycleCoverageTest` owns its verification order. Comments are removed before scanning, so a
 * commented-out call can neither satisfy nor hide from the gate.
 */
class BiometricPromptCryptoObjectCoverageTest {
    /** Every production prompt call passes a CryptoObject; new calls use authenticateWithCipher or are allow-listed. */
    @Test
    fun everyProductionPromptPassesACryptoObject() {
        val calls = mainSources().flatMap { (path, code) -> authenticateCalls(code).map { Triple(path, code, it) } }
        assertTrue("the scan must find the shared framework call and App Lock's call", calls.size >= 2)
        calls.forEach { (path, code, call) ->
            val reason = ALLOWED_WITHOUT_CRYPTO_OBJECT["$path:$call"]
            if (reason == null && !passesCryptoObject(code, call)) {
                fail("$path calls authenticate$call without a Keystore CryptoObject; use authenticateWithCipher")
            }
        }
    }

    /** The framework call lives only in the shared helper, built from a fresh cipher and a verifying callback. */
    @Test
    fun frameworkPromptsShareTheCipherBoundHelper() {
        val frameworkCalls =
            mainSources().flatMap { (path, code) ->
                authenticateCalls(code).filter { arguments(it).size == FRAMEWORK_ARGUMENTS }.map { path }
            }
        assertEquals(listOf(GATE_PATH), frameworkCalls)
        val gate = mainSource(GATE_PATH)
        val helper = gate.functionBody("authenticateWithCipher").compact()
        assertTrue("valcipher=createCipher()" in helper)
        val launch = "authenticate(BiometricPrompt.CryptoObject(cipher),cancellation,executor,callback(cipher))"
        assertTrue(launch in helper)
        assertTrue(
            "the helper must accept only a verifying callback",
            "callback:(expectedCipher:Cipher)->CipherBoundAuthenticationCallback" in gate.compact(),
        )
    }

    /** Raw key export, protected actions and device linking release only through their cipher-bound callbacks. */
    @Test
    fun rawKeyExportAndDeviceLinkingBindTheirPromptsToKeystoreCrypto() {
        listOf(
            PromptWiring(RAW_KEY_PATH, "PROTECTED_ACTION_CIPHER_GATE", "protectedActionCallback(", "onUnavailable()"),
            PromptWiring(
                path = DEVICE_LINK_PATH,
                gate = "DEVICE_LINK_CIPHER_GATE",
                callback = "deviceLinkCredentialCallback(",
                failClosed = "finish(CredentialOutcome.Unavailable)",
            ),
        ).forEach { wiring ->
            val code = mainSource(wiring.path).compact()
            val launch = ".authenticateWithCipher(createCipher=${wiring.gate}::createCipher,"
            assertTrue("${wiring.path} must authenticate with ${wiring.gate}", launch in code)
            val launchAt = code.indexOf(launch)
            val callbackAt = code.indexOf(wiring.callback, launchAt)
            assertTrue("${wiring.path} must release only through ${wiring.callback}", callbackAt > launchAt)
            val failure = code.indexOf(".onFailure", callbackAt)
            assertTrue("${wiring.path} must fail closed when no prompt can be shown", failure > callbackAt)
            assertTrue(wiring.failClosed in code.substring(failure, code.indexOf('}', failure)))
            assertFalse("${wiring.path} must not keep an unverified callback", "AuthenticationCallback()" in code)
        }
    }

    /** The credential-only device-link prompt uses a key only the device credential can authorize. */
    @Test
    fun deviceLinkKeyAcceptsOnlyTheDeviceCredential() {
        val gate = mainSource(DEVICE_LINK_PATH).propertyInitializerCall("DEVICE_LINK_CIPHER_GATE").compact()
        assertEquals("(\"white_noise_device_link_v1\",keyAuthenticators=KeyProperties.AUTH_DEVICE_CREDENTIAL)", gate)
        val rawKey = mainSource(RAW_KEY_PATH).propertyInitializerCall("PROTECTED_ACTION_CIPHER_GATE")
        assertEquals("(\"white_noise_protected_action_v1\")", rawKey)
    }

    /** A broken key is replaced before the prompt is shown; every use of every key needs fresh authentication. */
    @Test
    fun brokenKeysAreRecreatedAndEveryUseNeedsFreshAuthentication() {
        val gate = mainSource(GATE_PATH)
        // createCipher has an expression body, so slice it up to the next declaration rather than its first block.
        val createStart = gate.indexOf("fun createCipher(): Cipher =")
        val create = gate.substring(createStart, gate.indexOf("fun recreateCipher(")).compact()
        val invalid = create.indexOf("catch(error:InvalidKeyException)")
        assertTrue("an invalidated key must be replaced", invalid >= 0)
        val notAuthenticated = create.indexOf("if(errorisUserNotAuthenticatedException)throwerror", invalid)
        val recreate = create.indexOf("recreateCipher()", invalid)
        assertTrue("an unauthenticated key must stay closed", notAuthenticated in invalid until recreate)
        assertTrue("an unreadable key is replaced", "catch(_:UnrecoverableKeyException){recreateCipher()" in create)
        assertTrue("keyStore().deleteEntry(keyAlias)" in gate.functionBody("recreateCipher").compact())
        val secretKey = gate.functionBody("secretKey").compact()
        assertTrue(
            "an entry with no secret key must be replaced",
            "if(keyStore.containsAlias(keyAlias))keyStore.deleteEntry(keyAlias)" in secretKey,
        )
        assertTrue(".setUserAuthenticationRequired(true)" in secretKey)
        assertTrue("each use needs fresh auth", ".setUserAuthenticationParameters(0,keyAuthenticators)" in secretKey)
        assertTrue(
            "App Lock and protected actions keep biometric or device-credential keys",
            DEFAULT_AUTHENTICATORS in gate.compact(),
        )
        val appUnlock = mainSource(APP_UNLOCK_PATH)
        assertTrue("App Lock must share the gate", "AuthenticatedCipherGate(APP_UNLOCK_KEY_ALIAS)" in appUnlock)
    }

    /** Comment stripping keeps code and strings, and removes line, block and nested block comments. */
    @Test
    fun commentedOutCallsAreIgnored() {
        val source =
            """
            val a = "// not a comment" // prompt.authenticate(x, y)
            /* prompt.authenticate(a, b) /* nested */ still comment */
            prompt.authenticate(promptInfo, cryptoObject)
            """.trimIndent()

        val calls = authenticateCalls(source.withoutComments())

        assertEquals(listOf("(promptInfo, cryptoObject)"), calls)
        assertTrue("\"// not a comment\"" in source.withoutComments())
    }

    private data class PromptWiring(
        val path: String,
        val gate: String,
        val callback: String,
        val failClosed: String,
    )

    private fun passesCryptoObject(
        code: String,
        call: String,
    ): Boolean {
        val arguments = arguments(call)
        return when (arguments.size) {
            FRAMEWORK_ARGUMENTS -> arguments.first().startsWith("BiometricPrompt.CryptoObject(")
            ANDROIDX_ARGUMENTS -> {
                val crypto = arguments[1]
                Regex("""\bval\s+${Regex.escape(crypto)}\s*=\s*[\w.]*createCryptoObject\(\)""").containsMatchIn(code)
            }
            else -> false
        }
    }

    /** The parenthesised argument list of every `authenticate(` call in comment-free [code]. */
    private fun authenticateCalls(code: String): List<String> =
        Regex("""(?<!fun )\bauthenticate\(""")
            .findAll(code)
            .map { match ->
                code.kotlinBlockFrom(
                    openDelimiter = match.range.last,
                    description = "authenticate call",
                    opening = '(',
                    closing = ')',
                )
            }.toList()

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

    /** Every Kotlin and Java production source under `app/src/main`, comments removed, keyed by its path there. */
    private fun mainSources(): List<Pair<String, String>> {
        val root = appModuleFile("src/main")
        return root
            .walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .map { it.relativeTo(root).invariantSeparatorsPath to it.readText().withoutComments() }
            .toList()
    }

    private fun mainSource(path: String): String = appModuleSource("src/main/$path").withoutComments()

    /** The code with all whitespace removed, so assertions do not depend on line wrapping. */
    private fun String.compact(): String = filterNot(Char::isWhitespace)

    private companion object {
        const val PACKAGE = "java/dev/ipf/whitenoise/android"
        const val GATE_PATH = "$PACKAGE/AuthenticatedCipherGate.kt"
        const val APP_UNLOCK_PATH = "$PACKAGE/AppUnlockCryptoGate.kt"
        const val RAW_KEY_PATH = "$PACKAGE/ui/settings/RawKeyExportAuthentication.kt"
        const val DEVICE_LINK_PATH = "$PACKAGE/ui/devices/DeviceLinkConsent.kt"
        const val FRAMEWORK_ARGUMENTS = 4
        const val ANDROIDX_ARGUMENTS = 2
        const val DEFAULT_AUTHENTICATORS =
            "keyAuthenticators:Int=KeyProperties.AUTH_BIOMETRIC_STRONGorKeyProperties.AUTH_DEVICE_CREDENTIAL"

        /** `path:(arguments)` to the reason a prompt may run without a CryptoObject. Keep empty unless unavoidable. */
        val ALLOWED_WITHOUT_CRYPTO_OBJECT = emptyMap<String, String>()
    }
}

/**
 * Replaces line, block and nested block comments with spaces, keeping line breaks and string or character literals
 * intact, so source gates see only code.
 */
internal fun String.withoutComments(): String {
    val out = StringBuilder(length)
    var index = 0
    while (index < length) {
        val end =
            when {
                startsWith("//", index) -> indexOf('\n', index).let { if (it < 0) length else it }
                startsWith("/*", index) -> blockCommentEnd(index)
                startsWith("\"\"\"", index) -> literalEnd(index, "\"\"\"", escapes = false)
                this[index] == '"' -> literalEnd(index, "\"", escapes = true)
                this[index] == '\'' -> literalEnd(index, "'", escapes = true)
                else -> index + 1
            }
        val comment = startsWith("//", index) || startsWith("/*", index)
        for (position in index until end) out.append(if (comment && this[position] != '\n') ' ' else this[position])
        index = end
    }
    return out.toString()
}

private fun String.blockCommentEnd(start: Int): Int {
    var depth = 0
    var index = start
    while (index < length) {
        when {
            startsWith("/*", index) -> {
                depth++
                index += 2
            }
            startsWith("*/", index) -> {
                depth--
                index += 2
                if (depth == 0) return index
            }
            else -> index++
        }
    }
    return length
}

private fun String.literalEnd(
    start: Int,
    quote: String,
    escapes: Boolean,
): Int {
    var index = start + quote.length
    var end = -1
    while (end < 0 && index < length) {
        when {
            escapes && this[index] == '\\' -> index += 2
            startsWith(quote, index) -> end = index + quote.length
            this[index] == '\n' && quote.length == 1 -> end = index
            else -> index++
        }
    }
    return if (end < 0) length else end
}
