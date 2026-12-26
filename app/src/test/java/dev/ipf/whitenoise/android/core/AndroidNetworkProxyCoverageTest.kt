package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for #3547: every Android-owned HTTP, WebSocket, and DNS call outside MDK routes through
 * [AppNetworkPolicy] and [AppNetworkTransport], and `WhiteNoiseApplication.onCreate` binds the policy at startup.
 */
class AndroidNetworkProxyCoverageTest {
    /** Verifies `WhiteNoiseApplication.onCreate` attaches `AppNetworkPolicy` before background work runs. */
    @Test
    fun applicationOnCreateAttachesAppNetworkPolicy() {
        val onCreate = mainSource("WhiteNoiseApplication.kt").functionBody("onCreate")
        assertTrue(
            "WhiteNoiseApplication.onCreate must attach AppNetworkPolicy",
            "AppNetworkPolicy" in onCreate && ".attach(this)" in onCreate,
        )
    }

    /** Verifies every production OkHttpClient builder call applies `applyAppNetworkPolicy`. */
    @Test
    fun everyProductionOkHttpBuilderAppliesAppNetworkPolicy() {
        val files = allProductionKotlinFiles().filter { it.name != "AppNetworkTransport.kt" }
        var totalBuilders = 0
        val offenders = mutableListOf<String>()
        for (file in files) {
            val result = inspectOkHttpBuilders(file.invariantSeparatorsPath, file.readText())
            totalBuilders += result.builderCount
            offenders += result.offenders
        }
        assertTrue("Expected at least 4 production OkHttpClient builders, found $totalBuilders", totalBuilders >= 4)
        assertTrue(
            "Every production OkHttpClient.Builder() must call applyAppNetworkPolicy(): $offenders",
            offenders.isEmpty(),
        )
    }

    /** Verifies a neighbouring guarded builder cannot mask an earlier unguarded OkHttpClient.Builder(). */
    @Test
    fun unguardedBuilderFollowedByGuardedBuilderIsRejected() {
        val sample =
            """
            val unguarded = OkHttpClient.Builder()
            val guarded = OkHttpClient.Builder().applyAppNetworkPolicy().build()
            """.trimIndent()
        val result = inspectOkHttpBuilders("Sample.kt", sample)
        assertTrue("Expected unguarded builder to be flagged", result.offenders.size == 1)
    }

    private data class BuilderInspection(
        val builderCount: Int,
        val offenders: List<String>,
    )

    /** Checks each OkHttpClient.Builder() chain independently within [text]. */
    private fun inspectOkHttpBuilders(
        path: String,
        text: String,
    ): BuilderInspection {
        val builderPattern = Regex("""OkHttpClient\s*\.\s*Builder\s*\(""")
        val directCtorPattern = Regex("""\bOkHttpClient\s*\(\s*\)""")
        val offenders = mutableListOf<String>()
        if (directCtorPattern.containsMatchIn(text)) offenders += "$path (direct OkHttpClient())"
        val matches = builderPattern.findAll(text).toList()
        for ((index, match) in matches.withIndex()) {
            val nextBuilderStart = matches.getOrNull(index + 1)?.range?.first ?: text.length
            val buildEnd = text.indexOf(".build()", match.range.first)
            val chainEnd =
                if (buildEnd in match.range.first..nextBuilderStart) {
                    buildEnd
                } else {
                    minOf(nextBuilderStart, match.range.first + 600)
                }
            if (".applyAppNetworkPolicy(" !in text.substring(match.range.first, chainEnd)) {
                offenders += "$path@${match.range.first}"
            }
        }
        return BuilderInspection(matches.size, offenders)
    }

    /** Verifies no production source opens connections, raw sockets, or DNS outside approved chokepoints. */
    @Test
    fun noUnguardedUrlConnectionsOrDirectDnsCallsExistOutsideChokepoints() {
        val files = allProductionKotlinFiles()
        assertNoPatternOutsideAllowlist(files, Regex("""\.openConnection\s*\("""), setOf("AppNetworkTransport.kt"))
        assertNoPatternOutsideAllowlist(files, Regex("""\.openStream\s*\("""), emptySet())
        assertNoPatternOutsideAllowlist(
            files,
            Regex("""InetAddress\s*\.\s*getAllByName\s*\("""),
            setOf("AppNetworkTransport.kt", "RelayUrlPolicy.kt"),
        )
        assertNoPatternOutsideAllowlist(
            files,
            Regex("""InetAddress\s*::\s*getAllByName\b"""),
            setOf("AppNetworkTransport.kt"),
        )
        assertNoPatternOutsideAllowlist(
            files,
            Regex("""InetAddress\s*\.\s*getByName\s*\("""),
            setOf("AppNetworkPolicy.kt"),
        )
        assertNoPatternOutsideAllowlist(
            files,
            Regex("""DnsResolver\s*\.\s*getInstance\s*\("""),
            setOf("KeyPackageDeletionDnsResolver.kt"),
        )
        assertNoPatternOutsideAllowlist(
            files,
            Regex("""(?<![A-Za-z0-9_])Socket\s*\("""),
            setOf("Socks5Client.kt"),
        )

        val safeHttpsGet = mainSource("core/SafeHttpsGet.kt")
        assertTrue("AppNetworkTransport.resolveHost(" in safeHttpsGet)
        assertTrue("AppNetworkTransport.openHttpsConnection(" in safeHttpsGet)

        val relayResolve = mainSource("state/RelayUrlPolicy.kt").functionBody("relayUrlResolveTimeCheckResult")
        assertTrue("AppNetworkPolicy.currentRoute().skipsLocalRelayDns" in relayResolve)

        val kpDnsResolver = mainSource("state/KeyPackageDeletionDnsResolver.kt")
        assertTrue(
            "KeyPackageDeletionDnsResolver must check AppNetworkPolicy before platform DNS",
            "AppNetworkPolicy.currentRoute().skipsLocalRelayDns" in kpDnsResolver,
        )

        val kpDeletionResult = mainSource("state/KeyPackageDeletionResult.kt")
        assertTrue(
            "KeyPackageDeletionResult must check AppNetworkPolicy before relay DNS verification",
            "AppNetworkPolicy.currentRoute()" in kpDeletionResult,
        )
    }

    /** Verifies proxy credential fields in NetworkProxyScreen never use saveable Compose state. */
    @Test
    fun proxyCredentialFieldsNeverUseSaveableTextFieldState() {
        val screen = mainSource("ui/settings/NetworkProxyScreen.kt")
        assertTrue("val usernameField = remember { TextFieldState() }" in screen)
        assertTrue("val passwordField = remember { TextFieldState() }" in screen)
        val saveableCredential =
            Regex("""(?:usernameField|passwordField)\s*=\s*(?:rememberTextFieldState|rememberSaveable)""")
        assertTrue(
            "Proxy credential fields must never use saveable state",
            !saveableCredential.containsMatchIn(screen),
        )
    }

    private fun assertNoPatternOutsideAllowlist(
        files: List<File>,
        pattern: Regex,
        allowedFileNames: Set<String>,
    ) {
        val offenders =
            files.mapNotNull { file ->
                if (file.name in allowedFileNames) return@mapNotNull null
                if (pattern.containsMatchIn(file.readText())) file.invariantSeparatorsPath else null
            }
        assertTrue("Disallowed ${pattern.pattern} outside $allowedFileNames: $offenders", offenders.isEmpty())
    }

    private fun allProductionKotlinFiles(): List<File> {
        val flavorDirs = listOf("src/play/java", "src/zapstore/java")
        val flavorFiles =
            flavorDirs.flatMap { relative ->
                val dir = appModuleFile(relative)
                if (dir.exists()) {
                    dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
                } else {
                    emptyList()
                }
            }
        return (appMainKotlinFiles() + flavorFiles).sortedBy { it.invariantSeparatorsPath }
    }
}
