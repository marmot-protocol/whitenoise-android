package dev.ipf.whitenoise.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPrPreviewWorkflowCoverageTest {
    @Test
    fun optimizerDiagnosticsAreBoundToTheSameUnsignedPreviewWithoutEnteringPublisherInput() {
        val builder = workflowSource("android-pr-apk.yml")
        val publisher = workflowSource("android-pr-preview-publish.yml")

        assertTrue(
            "the optimized preview mapping must exist before artifact staging",
            "test -s \"\$mapping\"" in builder,
        )
        assertTrue(
            "diagnostics must retain the exact optimized mapping separately from the APK candidate",
            "cp \"\$mapping\" preview-diagnostic/mapping.txt" in builder &&
                "path: preview-diagnostic/" in builder,
        )
        assertTrue(
            "diagnostics must bind PR, channel, head, run and unsigned APK digest",
            "unsigned_apk_sha256=\$apk_sha256" in builder &&
                "head_sha=\$PREVIEW_HEAD_SHA" in builder &&
                "channel=\$PR_PREVIEW_CHANNEL" in builder &&
                "run_number=\$GITHUB_RUN_NUMBER" in builder,
        )
        assertTrue(
            "mapping bytes must carry their own checksum",
            "(cd preview-diagnostic && sha256sum mapping.txt > SHA256SUMS)" in builder,
        )
        assertTrue(
            "stable and isolated diagnostic artifacts must be namespaced away from signable candidates",
            "name: pr-preview-\${{ matrix.channel }}-diagnostics" in builder,
        )
        assertFalse(
            "the privileged publisher must never download or process untrusted mapping diagnostics",
            "-diagnostics" in publisher,
        )
    }

    @Test
    fun previewRequestsRunOnlyFromTheDefaultBranchWorkflow() {
        val builder = workflowSource("android-pr-apk.yml")
        assertTrue(
            "the request job must reject dispatches from any ref but master",
            "github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/master'" in builder,
        )
        assertFalse(
            "an unrestricted dispatch condition lets a branch copy of this workflow request builds",
            "      github.event_name == 'workflow_dispatch' ||" in builder,
        )
    }

    @Test
    fun reproVerifyCachesOnlyInputsThatAreVerifiedOnUse() {
        val repro = workflowSource("android-repro-verify.yml")
        assertFalse(
            "the unverified Gradle wrapper distribution must not cross runs through the cache",
            "repro-gradle-home/wrapper" in repro,
        )
        assertFalse(
            "a broad restore key can restore an unrelated input entry",
            "restore-keys:" in repro,
        )
        assertTrue(
            "verified dependency inputs stay cached",
            "repro-gradle-home/caches/modules-2" in repro &&
                "repro-gradle-home/caches/whitenoise/marmotkit" in repro,
        )
    }

    /** Preview signing runs inside the protected preview-signing environment and no other workflow reads its keys. */
    @Test
    fun previewSigningSecretsStayBehindThePreviewSigningEnvironment() {
        val publisher = workflowSource("android-pr-preview-publish.yml")
        val jobsLines = publisher.substringAfter("\njobs:\n", missingDelimiterValue = "").lines()
        val jobKeyPattern = Regex("""^  ([A-Za-z0-9_-]+):(?:\s*(?:#.*)?)?$""")
        val stepsKeyPattern = Regex("""^    steps:(?:\s*(?:#.*)?)?$""")
        val jobKeys = jobsLines.mapNotNull { jobKeyPattern.matchEntire(it)?.groupValues?.get(1) }
        assertTrue(
            "android-pr-preview-publish.yml must define only prepare and publish jobs",
            jobKeys == listOf("prepare", "publish"),
        )

        val prepareIndex = jobsLines.indexOfFirst { jobKeyPattern.matchEntire(it)?.groupValues?.get(1) == "prepare" }
        val publishIndex = jobsLines.indexOfFirst { jobKeyPattern.matchEntire(it)?.groupValues?.get(1) == "publish" }
        val prepareLines = jobsLines.subList(prepareIndex + 1, publishIndex)
        val publishHeaderLines =
            jobsLines
                .drop(publishIndex + 1)
                .takeWhile { line -> !stepsKeyPattern.matches(line) && !Regex("""^  [^\s#]""").containsMatchIn(line) }

        val envLinePattern = Regex("""^    environment:\s*android-preview-signing(?:\s*(?:#.*)?)?$""")
        assertTrue(
            "publish job header must declare the protected android-preview-signing environment",
            publishHeaderLines.any(envLinePattern::matches),
        )
        assertFalse(
            "prepare job must not enter a signing environment",
            prepareLines.any { it.startsWith("    environment:") },
        )
        assertFalse(
            "prepare job must not reference preview signing secrets",
            prepareLines.any { "PR_PREVIEW_" in it },
        )

        val forbiddenInSiblings =
            listOf(
                "android-preview-signing",
                "PR_PREVIEW_KEYSTORE",
                "PR_PREVIEW_KEY_ALIAS",
                "PR_PREVIEW_KEY_PASSWORD",
                "PR_PREVIEW_CERT_SHA256",
            )
        val otherWorkflows =
            repositoryFile(".github/workflows")
                .listFiles { file -> file.isFile && (file.name.endsWith(".yml") || file.name.endsWith(".yaml")) }
                .orEmpty()
                .filterNot { it.name == "android-pr-preview-publish.yml" }
        assertTrue("expected sibling workflows to scan", otherWorkflows.isNotEmpty())
        for (workflow in otherWorkflows) {
            val content = workflow.readText()
            for (token in forbiddenInSiblings) {
                assertFalse(
                    "${workflow.name} must not reference $token",
                    token in content,
                )
            }
        }
    }

    private fun workflowSource(name: String): String = repositorySource(".github/workflows/$name")
}
