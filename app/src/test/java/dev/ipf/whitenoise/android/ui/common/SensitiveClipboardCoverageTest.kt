package dev.ipf.whitenoise.android.ui.common

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant gate for #3805: a secret copied to the clipboard is removed again on a deadline. */
class SensitiveClipboardCoverageTest {
    /** No other production function builds a sensitive clip and writes it to the clipboard itself. */
    @Test fun onlyTheTimedHelperWritesSensitiveClips() {
        val root = appModuleFile("src/main/java")
        val writers =
            root
                .walkTopDown()
                .filter { it.extension == "kt" }
                .filter { file ->
                    file.motionOwnerSource().let { "EXTRA_IS_SENSITIVE" in it && "setPrimaryClip" in it }
                }.flatMap { file ->
                    val source = file.motionOwnerSource()
                    blockFunctions(source)
                        .filter { (_, body) -> "EXTRA_IS_SENSITIVE" in body && "setPrimaryClip" in body }
                        .map { (name, _) -> "${file.relativeTo(root).invariantSeparatorsPath}#$name" }
                }.toList()
        assertEquals(listOf(HELPER), writers)
    }

    /**
     * A superseded attempt must not clear the clipboard, so the spent-link cleanup runs after the attempt-token
     * check. `RemoteSignerPairingTest` owns the cleanup's place after the connect and before the account handoff.
     */
    @Test fun pairingRetiresTheBunkerLinkOnlyForTheCurrentAttempt() {
        val path = "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/remotesigner/RemoteSignerPairing.kt"
        val pairing = appModuleSource(path).functionBody("pair")
        val tokenCheck = pairing.indexOf("if (token != attempt) return")
        assertTrue(tokenCheck >= 0)
        assertTrue(pairing.indexOf("host.onBunkerLinkSpent(") > tokenCheck)
    }

    /** The private key goes through the helper and the public key stays an ordinary copy. */
    @Test fun profileKeysSecretsUseTheTimedHelper() {
        val screen = appModuleSource(ACCOUNT_KEYS)
        assertTrue("copySensitiveToClipboard(context, privateKeyLabel, " in screen)
        assertTrue("copier.copy(npub, publicKeyLabel)" in screen)
        assertTrue("EXTRA_IS_SENSITIVE" !in appModuleSource(PUBLIC_COPY).functionBody("copyToClipboard"))
    }

    /** Regression guard for #4151. */
    @Test fun onlyAllowlistedFilesWriteTheClipboardDirectly() {
        val root = appModuleFile("src/main/java")
        val direct = Regex("""LocalClipboardManager|setClipEntry|setPrimaryClip|\bLocalClipboard\b""")
        val writers =
            root
                .walkTopDown()
                .filter { it.extension == "kt" && direct.containsMatchIn(it.motionOwnerSource()) }
                .map { it.relativeTo(root).invariantSeparatorsPath.removePrefix("dev/ipf/whitenoise/android/ui/") }
                .sorted()
                .toList()
        assertEquals(DIRECT_WRITERS, writers)
    }

    /**
     * Unconditional `clearSensitiveClipboard` is restricted to the deadline worker and ownership-checked helpers;
     * sign-out, account wipe, and Erase all app data must go through `clearOwnedSensitiveClipboard`.
     */
    @Test fun onlyAllowlistedCallersClearTheClipboardUnconditionally() {
        val root = appModuleFile("src/main/java")
        val unconditionalCall = Regex("""(?<!\bfun\s)\bclearSensitiveClipboard\s*\(""")
        val callers =
            root
                .walkTopDown()
                .filter { it.extension == "kt" && unconditionalCall.containsMatchIn(it.motionOwnerSource()) }
                .map { it.relativeTo(root).invariantSeparatorsPath.removePrefix("dev/ipf/whitenoise/android/") }
                .sorted()
                .toList()
        assertEquals(UNCONDITIONAL_CLEAR_CALLERS, callers)

        val clipboardFunctions =
            blockFunctions(appModuleFile(CLIPBOARD).motionOwnerSource())
                .filter { (name, body) -> name != "clearSensitiveClipboard" && unconditionalCall.containsMatchIn(body) }
                .map { (name, _) -> name }
                .sorted()
                .toList()
        assertEquals(CLIPBOARD_UNCONDITIONAL_CLEAR_FUNCTIONS, clipboardFunctions)

        assertTrue(
            "clearOwnedSensitiveClipboard(" in appModuleSource(ERASE_ALL).functionBody("clearPlatformSurfaces"),
        )
        val cleanup = appModuleSource(RESIDUE_CLEANUP)
        assertTrue("clearOwnedSensitiveClipboard(" in cleanup.functionBody("clearSignedOutAccountResidue"))
        assertTrue("clearOwnedSensitiveClipboard(" in cleanup.functionBody("clearWipedAccountResidue"))
    }

    /** Pairs each block-bodied function name with its body; expression bodies cannot hold two statements. */
    private fun blockFunctions(source: String): Sequence<Pair<String, String>> =
        FUNCTION.findAll(source).mapNotNull { match ->
            val parametersStart = match.range.last
            val parameters =
                source.kotlinBlockFrom(parametersStart, "parameters of ${match.groupValues[1]}", '(', ')')
            val afterParameters = parametersStart + parameters.length
            val bodyStart = source.indexOf('{', afterParameters)
            if (bodyStart < 0 || '=' in source.substring(afterParameters, bodyStart)) return@mapNotNull null
            match.groupValues[1] to source.kotlinBlockFrom(bodyStart, "function ${match.groupValues[1]}")
        }

    private companion object {
        val FUNCTION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w<>?,*. ]+\.)?(\w+)\s*\(""")
        const val CLIPBOARD = "src/main/java/dev/ipf/whitenoise/android/ui/common/Clipboard.kt"
        const val PUBLIC_COPY = "src/main/java/dev/ipf/whitenoise/android/ui/common/ClipboardCopier.kt"
        const val ACCOUNT_KEYS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysScreen.kt"
        const val ERASE_ALL = "src/main/java/dev/ipf/whitenoise/android/state/AndroidAppDataErase.kt"
        const val RESIDUE_CLEANUP = "src/main/java/dev/ipf/whitenoise/android/state/AccountResidueCleanup.kt"
        val DIRECT_WRITERS =
            listOf("common/Clipboard.kt", "common/ClipboardCopier.kt", "conversation/messages/MessageBubble.kt")
        val UNCONDITIONAL_CLEAR_CALLERS =
            listOf(
                "ui/common/Clipboard.kt",
                "ui/onboarding/OnboardingScreen.kt",
                "ui/onboarding/remotesigner/BunkerClipboardPaste.kt",
                "ui/profile/AddIdentitySheet.kt",
            )
        val CLIPBOARD_UNCONDITIONAL_CLEAR_FUNCTIONS =
            listOf("clearOwnedSensitiveClipboard", "clearSensitiveClipIfUnchanged", "doWork")
        const val HELPER = "dev/ipf/whitenoise/android/ui/common/Clipboard.kt#copySensitiveToClipboard"
    }
}
