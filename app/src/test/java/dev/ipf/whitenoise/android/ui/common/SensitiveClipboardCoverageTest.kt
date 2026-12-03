package dev.ipf.whitenoise.android.ui.common

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #3805: a secret copied to the clipboard is removed again on a deadline. Only
 * [copySensitiveToClipboard] may build a sensitive clip and write it itself, and it schedules the clear. Chat
 * content is marked without a deadline only by the private markSensitive helper inside [ClipboardCopier];
 * [ChatCopyPrivacyCoverageTest] owns that path.
 */
class SensitiveClipboardCoverageTest {
    /** No other production function builds a sensitive clip and writes it to the clipboard itself. */
    @Test
    fun onlyTheTimedHelperWritesSensitiveClips() {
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

    /** The helper replaces any pending clear with durable work on the shared lifetime. */
    @Test
    fun helperSchedulesTheClear() {
        val body = appModuleSource(CLIPBOARD).functionBody("copySensitiveToClipboard")
        assertTrue("EXTRA_IS_SENSITIVE" in body)
        assertTrue("setInitialDelay(SENSITIVE_CLIP_LIFETIME_MS" in body)
        assertTrue("enqueueUniqueWork(SENSITIVE_CLIP_CLEAR_WORK, ExistingWorkPolicy.REPLACE" in body)
    }

    /** The signed-in UI may leave composition during handoff, so the spent-link cleanup must run before it. */
    @Test
    fun pairingRetiresTheBunkerLinkBeforeTheAccountHandoff() {
        val path = "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/remotesigner/RemoteSignerPairing.kt"
        val pairing = appModuleSource(path).functionBody("pair")
        val cleanup = pairing.indexOf("host.onBunkerLinkSpent(")
        assertTrue(cleanup > pairing.indexOf("active.connect()"))
        assertTrue(cleanup > pairing.indexOf("if (token != attempt) return"))
        assertTrue(cleanup in 0 until pairing.indexOf("handOffToAccount("))
    }

    /** Both Profile keys secrets go through the helper; the public key stays an ordinary copy. */
    @Test
    fun profileKeysSecretsUseTheTimedHelper() {
        val screen = appModuleSource(ACCOUNT_KEYS)
        assertTrue("copySensitiveToClipboard(context, privateKeyLabel, " in screen)
        assertTrue("copySensitiveToClipboard(context, encryptedBackupLabel, " in screen)
        assertTrue("copier.copy(npub, publicKeyLabel, sensitive = false)" in screen)
        assertTrue("EXTRA_IS_SENSITIVE" !in appModuleSource(PUBLIC_COPY).functionBody("copyToClipboard"))
    }

    /** Only [ClipboardCopier] can mark chat content, and the marking helper never writes a clip by itself. */
    @Test
    fun chatMarkingStaysPrivateToTheCopier() {
        val copier = appModuleSource(PUBLIC_COPY)
        assertTrue("private fun ClipData.markSensitive()" in copier)
        assertTrue("setPrimaryClip" !in copier.functionBody("markSensitive"))
    }

    /**
     * Regression guard for #4151. The clipboard edge is confined to the public and sensitive writers
     * and the Compose adapter that passes native selection clips to [ClipboardCopier].
     */
    @Test
    fun onlyAllowlistedFilesWriteTheClipboardDirectly() {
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
        val DIRECT_WRITERS =
            listOf(
                "common/Clipboard.kt",
                "common/ClipboardCopier.kt",
                "conversation/messages/MessageBubble.kt",
            )
        const val HELPER = "dev/ipf/whitenoise/android/ui/common/Clipboard.kt#copySensitiveToClipboard"
    }
}
