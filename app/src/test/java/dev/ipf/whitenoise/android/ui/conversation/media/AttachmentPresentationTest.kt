package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentOpenIntentClaim
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.AutomaticBacklogStoppedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

@Suppress("LargeClass")
class AttachmentPresentationTest {
    /** Remote reply filenames cannot expose paths, controls, or bidi spoofing. */
    @Test
    fun replyDisplayNameRemovesPathsAndDirectionalSpoofing() {
        assertEquals("release.apk", safeAttachmentDisplayName("../../release.apk"))
        assertEquals("report.apk", safeAttachmentDisplayName("folder/report.\u202Eapk"))
        assertEquals("release candidate.apk", safeAttachmentDisplayName("release\ncandidate.apk"))
        assertNull(safeAttachmentDisplayName(".."))
        assertNull(safeAttachmentDisplayName("\u202E"))
    }

    @Test
    fun commonMimeTypesUseHumanFriendlyLabelsAndSemanticCategories() {
        val cases =
            listOf(
                Triple(
                    "application/vnd.android.package-archive",
                    "release.bin",
                    "APK" to AttachmentIconCategory.AndroidPackage,
                ),
                Triple("application/pdf", "paper.bin", "PDF" to AttachmentIconCategory.Pdf),
                Triple("application/zip", "bundle.bin", "ZIP" to AttachmentIconCategory.Archive),
                Triple(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "notes.bin",
                    "DOCX" to AttachmentIconCategory.Document,
                ),
                Triple(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "budget.bin",
                    "XLSX" to AttachmentIconCategory.Spreadsheet,
                ),
                Triple(
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "deck.bin",
                    "PPTX" to AttachmentIconCategory.Presentation,
                ),
                Triple("text/markdown", "readme.bin", "Markdown" to AttachmentIconCategory.Text),
                Triple("application/json", "payload.bin", "JSON" to AttachmentIconCategory.Code),
                // MIME normalisation handles case, whitespace and parameters.
                Triple("  Application/PDF ; charset=binary ", "file.dat", "PDF" to AttachmentIconCategory.Pdf),
                // Generic MIME uses a recognised safe extension, including compound archives.
                Triple("application/octet-stream", "release.APK", "APK" to AttachmentIconCategory.AndroidPackage),
                Triple("", "backup.tar.gz", "TAR.GZ" to AttachmentIconCategory.Archive),
                // A known MIME wins over a conflicting filename extension.
                Triple("application/pdf", "definitely-not-an-app.apk", "PDF" to AttachmentIconCategory.Pdf),
                // Code and media extensions keep recognisable short formats.
                Triple("application/octet-stream", "Main.kt", "KT" to AttachmentIconCategory.Code),
                Triple("image/jpeg", "photo.jpeg", "JPG" to AttachmentIconCategory.Image),
            )
        cases.forEach { (mime, name, expected) ->
            val actual = resolveAttachmentPresentation(mime, name)
            assertEquals("mime=$mime name=$name", expected.first, actual.formatLabel)
            assertEquals("mime=$mime name=$name", expected.second, actual.iconCategory)
        }
    }

    @Test
    fun familyMimeOnlyUsesAnExtensionFromTheSameFamily() {
        val presentation = resolveAttachmentPresentation("text/plain", "misleading.apk")
        assertNull(presentation.formatLabel)
        assertEquals(AttachmentIconCategory.Text, presentation.iconCategory)
    }

    @Test
    fun unknownVendorMimeNeverLeaksRawMimeJargon() {
        val withExtension = resolveAttachmentPresentation("application/vnd.acme.machine-part", "board.pcb")
        val withoutExtension = resolveAttachmentPresentation("application/vnd.acme.machine-part", "README")
        assertEquals("PCB", withExtension.formatLabel)
        assertEquals(AttachmentIconCategory.Generic, withExtension.iconCategory)
        assertNull(withoutExtension.formatLabel)
        assertFalse(withExtension.formatLabel!!.contains("VND", ignoreCase = true))
    }

    @Test
    fun unsafeOrUnboundedExtensionsFallBackToGenericFile() {
        val bidi = resolveAttachmentPresentation("application/octet-stream", "report.\u202Eapk")
        val tooLong = resolveAttachmentPresentation("", "report.thisextensionistoolong")
        assertNull(bidi.formatLabel)
        assertNull(tooLong.formatLabel)
        assertTrue(bidi.iconCategory == AttachmentIconCategory.Generic)
        assertTrue(tooLong.iconCategory == AttachmentIconCategory.Generic)
    }

    @Test
    fun verifiedApkFilenameAndAliasesAlwaysRequirePackageValidation() {
        var archiveChecks = 0
        val validArchive = {
            archiveChecks += 1
            true
        }
        assertEquals(
            AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
            classifyAttachmentOpen("", "../release.APK", isValidAndroidPackage = validArchive),
        )
        assertEquals(
            AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
            classifyAttachmentOpen(
                " Application/Octet-Stream ; charset=binary ",
                "release.apk",
                isValidAndroidPackage = validArchive,
            ),
        )
        assertEquals(
            AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
            classifyAttachmentOpen("application/zip", "release.apk", isValidAndroidPackage = validArchive),
        )
        assertEquals(
            AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
            classifyAttachmentOpen(
                "application/x-zip-compressed",
                "release.apk",
                isValidAndroidPackage = validArchive,
            ),
        )
        // Conflicting non-APK peer MIME metadata never bypasses APK classification for `.apk` files.
        listOf("application/pdf", "image/png", "text/plain", "application/x-apk", "application/apk").forEach { mime ->
            assertEquals(
                mime,
                AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
                classifyAttachmentOpen(mime, "misleading.apk", isValidAndroidPackage = validArchive),
            )
            assertEquals(
                mime,
                AttachmentOpenClassification.InvalidAndroidPackage,
                classifyAttachmentOpen(mime, "misleading.apk") { false },
            )
        }
        // APK MIME aliases require package validation even with a non-APK filename.
        listOf("application/x-apk", "application/apk", "application/vnd.android.package").forEach { alias ->
            assertEquals(
                alias,
                AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME),
                classifyAttachmentOpen(alias, "photo.png", isValidAndroidPackage = validArchive),
            )
            assertEquals(
                alias,
                AttachmentOpenClassification.InvalidAndroidPackage,
                classifyAttachmentOpen(alias, "photo.png") { false },
            )
        }
        // Invisible characters in the filename cannot disguise an `.apk` extension.
        assertEquals(
            AttachmentOpenClassification.InvalidAndroidPackage,
            classifyAttachmentOpen("image/png", "evil.a\u200Bpk") { false },
        )
        assertEquals(12, archiveChecks)
    }

    /** Play builds reject APK candidates before invoking native ZipFile archive validation. */
    @Test
    fun playBuildsRefuseApkCandidatesWithoutInvokingArchiveValidation() {
        var archiveChecks = 0
        val unexpectedArchiveCheck = {
            archiveChecks += 1
            true
        }
        val candidates =
            listOf(
                ANDROID_PACKAGE_MIME to "release.apk",
                GENERIC_BINARY_MIME to "release.apk",
                "image/png" to "evil.apk",
                "image/png" to "evil.a\u200Bpk",
                "application/x-apk" to "payload.bin",
                "application/apk" to "payload.bin",
                "application/vnd.android.package" to "payload.bin",
            )
        candidates.forEach { (mime, name) ->
            assertEquals(
                "$mime / $name",
                AttachmentOpenClassification.UnsupportedAndroidPackage,
                classifyAttachmentOpen(
                    mime,
                    name,
                    selfUpdateEnabled = false,
                    isValidAndroidPackage = unexpectedArchiveCheck,
                ),
            )
        }
        assertEquals(0, archiveChecks)
    }

    /** Split-APK bundle extensions are classified as unsupported regardless of peer MIME or archive contents. */
    @Test
    fun splitApkBundleExtensionsAreRejectedAcrossAllMimes() {
        var archiveChecks = 0
        val validArchive = {
            archiveChecks += 1
            true
        }
        val mimes = listOf("", GENERIC_BINARY_MIME, "application/zip", "image/png", ANDROID_PACKAGE_MIME)
        val names = listOf("bundle.apks", "bundle.XAPK", "bundle.apkm", "../nested/bundle.xa\u200Bpk")
        mimes.forEach { mime ->
            names.forEach { name ->
                assertTrue(name, isSplitAndroidPackageFileName(name))
                assertEquals(
                    "$mime / $name",
                    AttachmentOpenClassification.UnsupportedAndroidPackage,
                    classifyAttachmentOpen(mime, name, isValidAndroidPackage = validArchive),
                )
            }
        }
        assertFalse(isSplitAndroidPackageFileName("release.apk"))
        assertFalse(isSplitAndroidPackageFileName("notes.pdf"))
        assertEquals(0, archiveChecks)
    }

    /** Markup and script attachments open as text, so no viewer runs their code or fetches their resources. */
    @Test
    fun activeContentOpensAsPlainText() {
        listOf(
            "text/html",
            " Text/HTML ; charset=utf-8",
            "application/xhtml+xml",
            "image/svg+xml",
            "application/xml",
            "text/javascript",
            "application/rss+xml",
            "message/rfc822",
        ).forEach { mime ->
            assertEquals(
                mime,
                AttachmentOpenClassification.Ready("text/plain"),
                classifyAttachmentOpen(mime, "page") { false },
            )
        }
        assertEquals(
            AttachmentOpenClassification.Ready("text/plain"),
            classifyAttachmentOpen("application/pdf", "page.html") { false },
        )
        // Invisible characters are stripped from the cached name, so they cannot hide an active extension.
        listOf("page.ht\u200Bml", "page.svg\u202E", "dir/page.htm\u2066").forEach { name ->
            assertEquals(
                name,
                AttachmentOpenClassification.Ready("text/plain"),
                classifyAttachmentOpen("application/pdf", name) { false },
            )
        }
        assertEquals(
            AttachmentOpenClassification.Ready("application/json"),
            classifyAttachmentOpen("application/json", "data.json") { false },
        )
    }

    @Test
    fun htmlExtensionsOpenAsInertTextEvenWithGenericMetadata() {
        for (extension in listOf("htm", "HTML", "xhtml")) {
            assertEquals(
                AttachmentOpenClassification.Ready("text/plain"),
                classifyAttachmentOpen(
                    "application/octet-stream",
                    "page.$extension",
                ) {
                    false
                },
            )
        }
    }

    @Test
    fun platformTypedActiveExtensionsAreInert() {
        val platform =
            mapOf("feed" to "application/example+xml", "archive" to "message/rfc822", "pdf" to "application/pdf")
        listOf("FEED", "archive").forEach { extension ->
            assertTrue(extension, isActiveContentExtension(extension, platform::get))
        }
        listOf("xsd", "RSS", "atom", "eml").forEach { extension ->
            assertTrue(extension, isActiveContentExtension(extension) { null })
        }
        assertFalse(isActiveContentExtension("pdf", platform::get))
        assertFalse(isActiveContentExtension("bin", platform::get))
        assertTrue(isActiveContentExtension("html") { null })
    }

    @Test
    fun activeDocumentExtensionsAreCachedAsText() {
        listOf("html", "HTM", "svg", "xhtml", "xml", "js", "mhtml", "hta").forEach { extension ->
            assertEquals(extension, "txt", inertDocumentExtension(extension, "application/pdf"))
        }
        listOf("pdf", "txt", "docx", "bin", "json").forEach { extension ->
            assertEquals(extension, inertDocumentExtension(extension, "application/pdf"))
        }
        // Split-APK bundles are always neutralized to opaque binary files on both flavors.
        listOf("apks", "APKS", "xapk", "apkm").forEach { extension ->
            val zapstore = inertDocumentExtension(extension, "application/zip", selfUpdateEnabled = true)
            val play = inertDocumentExtension(extension, "application/zip", selfUpdateEnabled = false)
            assertEquals(extension, "bin", zapstore)
            assertEquals(extension, "bin", play)
        }
        // APKs retain `.apk` only when self-update is enabled; Play builds neutralize them to `.bin`.
        assertEquals("apk", inertDocumentExtension("apk", ANDROID_PACKAGE_MIME, selfUpdateEnabled = true))
        assertEquals("bin", inertDocumentExtension("apk", ANDROID_PACKAGE_MIME, selfUpdateEnabled = false))
        assertEquals("bin", inertDocumentExtension("apk", "image/png", selfUpdateEnabled = false))
        assertEquals("bin", inertDocumentExtension("png", "application/x-apk", selfUpdateEnabled = false))
    }

    /** An active sender type opens as text, so its cached copy must be typed as text even without a name hint. */
    @Test
    fun activeDocumentMimeTypesAreCachedAsText() {
        listOf("text/html; charset=utf-8", "IMAGE/SVG+XML", "application/xhtml+xml", "application/rss+xml").forEach {
            assertEquals(it, "txt", inertDocumentExtension("bin", it))
            assertEquals(it, "txt", inertDocumentExtension("pdf", it))
        }
        assertEquals("bin", inertDocumentExtension("bin", "application/octet-stream"))
        assertEquals("pdf", inertDocumentExtension("pdf", "application/pdf; charset=binary"))
    }

    /** Any APK MIME alias, `.apk` filename, or split-APK extension routes through package handling. */
    @Test
    fun installerHandoffCandidateCapturesAliasesConflictingMimesAndSplitBundles() {
        assertTrue(isAndroidPackageOpenCandidate(ANDROID_PACKAGE_MIME, "payload.bin"))
        assertTrue(isAndroidPackageOpenCandidate("application/x-apk", "payload.bin"))
        assertTrue(isAndroidPackageOpenCandidate("application/apk", "payload.bin"))
        assertTrue(isAndroidPackageOpenCandidate("application/vnd.android.package", "payload.bin"))
        assertTrue(isAndroidPackageOpenCandidate(GENERIC_BINARY_MIME, "release.APK"))
        assertTrue(isAndroidPackageOpenCandidate("", "release.apk"))
        assertTrue(isAndroidPackageOpenCandidate("application/zip", "release.apk"))
        assertTrue(isAndroidPackageOpenCandidate("application/x-zip-compressed", "release.apk"))
        assertTrue(isAndroidPackageOpenCandidate("application/pdf", "misleading.apk"))
        assertTrue(isAndroidPackageOpenCandidate("image/png", "evil.apk"))
        assertTrue(isAndroidPackageOpenCandidate("application/zip", "bundle.apks"))
        assertTrue(isAndroidPackageOpenCandidate("image/png", "bundle.xapk"))
        assertTrue(isAndroidPackageOpenCandidate(GENERIC_BINARY_MIME, "bundle.apkm"))
        assertFalse(isAndroidPackageOpenCandidate(GENERIC_BINARY_MIME, "notes.pdf"))
    }

    @Test
    fun genericApkFilenameRejectsAnArtifactThatIsNotAnAndroidPackage() {
        assertEquals(
            AttachmentOpenClassification.InvalidAndroidPackage,
            classifyAttachmentOpen(GENERIC_BINARY_MIME, "release.apk") { false },
        )
        assertEquals(
            AttachmentOpenClassification.InvalidAndroidPackage,
            classifyAttachmentOpen("application/zip", "release.apk") { false },
        )
    }

    @Test
    fun explicitPackageMimeStillRequiresPackageValidation() {
        var archiveChecks = 0
        val unexpectedCheck = {
            archiveChecks += 1
            false
        }
        assertEquals(
            AttachmentOpenClassification.Ready(GENERIC_BINARY_MIME),
            classifyAttachmentOpen("", "notes.pdf", isValidAndroidPackage = unexpectedCheck),
        )
        assertEquals(
            AttachmentOpenClassification.InvalidAndroidPackage,
            classifyAttachmentOpen(
                " Application/Vnd.Android.Package-Archive ",
                "payload.bin",
                isValidAndroidPackage = unexpectedCheck,
            ),
        )
        assertEquals(1, archiveChecks)
    }

    @Test
    fun zapstoreApkOpenRequestsMissingInstallerPermissionOnlyWhenRequired() {
        assertTrue(
            requiresAndroidPackageInstallPermission(
                mediaType = ANDROID_PACKAGE_MIME,
                selfUpdateEnabled = true,
                sdkInt = 37,
                canRequestPackageInstalls = { false },
            ),
        )
        assertFalse(
            requiresAndroidPackageInstallPermission(
                mediaType = ANDROID_PACKAGE_MIME,
                selfUpdateEnabled = true,
                sdkInt = 37,
                canRequestPackageInstalls = { true },
            ),
        )
        assertFalse(
            requiresAndroidPackageInstallPermission(
                mediaType = "application/pdf",
                selfUpdateEnabled = true,
                sdkInt = 37,
                canRequestPackageInstalls = { false },
            ),
        )
        assertFalse(
            requiresAndroidPackageInstallPermission(
                mediaType = ANDROID_PACKAGE_MIME,
                selfUpdateEnabled = false,
                sdkInt = 37,
                canRequestPackageInstalls = { false },
            ),
        )
        assertFalse(
            requiresAndroidPackageInstallPermission(
                mediaType = ANDROID_PACKAGE_MIME,
                selfUpdateEnabled = true,
                sdkInt = 25,
                canRequestPackageInstalls = { false },
            ),
        )
    }

    @Test
    fun installerPermissionReturnRetriesTheOriginalAttachmentOpen() =
        runTest {
            val source = File("agent-build.apk")
            val openRequests = mutableListOf<Triple<File, String, String>>()
            var permissionRequests = 0

            val result =
                openAttachmentWithInstallerPermission(
                    source = source,
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "agent-build.apk",
                    open = { requestedSource, requestedMediaType, requestedFileName ->
                        openRequests += Triple(requestedSource, requestedMediaType, requestedFileName)
                        if (openRequests.size == 1) {
                            OpenAttachmentResult.InstallPermissionRequired
                        } else {
                            OpenAttachmentResult.Opened
                        }
                    },
                    requestInstallPermission = {
                        permissionRequests += 1
                        true
                    },
                )

            assertEquals(OpenAttachmentResult.Opened, result)
            assertEquals(
                listOf(
                    Triple(source, ANDROID_PACKAGE_MIME, "agent-build.apk"),
                    Triple(source, ANDROID_PACKAGE_MIME, "agent-build.apk"),
                ),
                openRequests,
            )
            assertEquals(1, permissionRequests)
        }

    @Test
    fun deniedInstallerPermissionDoesNotRetryOrReportGenericFailure() =
        runTest {
            var opens = 0
            val result =
                openAttachmentWithInstallerPermission(
                    source = File("agent-build.apk"),
                    mediaType = GENERIC_BINARY_MIME,
                    fileName = "agent-build.apk",
                    open = { _, _, _ ->
                        opens += 1
                        OpenAttachmentResult.InstallPermissionRequired
                    },
                    requestInstallPermission = { false },
                )

            assertEquals(OpenAttachmentResult.InstallPermissionDenied, result)
            assertEquals(1, opens)
        }

    @Test
    fun unavailableInstallerSettingsDoesNotRetry() =
        runTest {
            var opens = 0
            val result =
                openAttachmentWithInstallerPermission(
                    source = File("agent-build.apk"),
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "agent-build.apk",
                    open = { _, _, _ ->
                        opens += 1
                        OpenAttachmentResult.InstallPermissionRequired
                    },
                    requestInstallPermission = { throw ActivityNotFoundException("missing settings") },
                )

            assertEquals(OpenAttachmentResult.InstallPermissionUnavailable, result)
            assertEquals(1, opens)
        }

    @Test
    fun unexpectedInstallerSettingsRuntimeFailureIsDeterministic() =
        runTest {
            val result =
                openAttachmentWithInstallerPermission(
                    source = File("agent-build.apk"),
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "agent-build.apk",
                    open = { _, _, _ -> OpenAttachmentResult.InstallPermissionRequired },
                    requestInstallPermission = { throw UnsupportedOperationException("platform failure") },
                )

            assertEquals(OpenAttachmentResult.InstallPermissionUnavailable, result)
        }

    @Test
    fun installerPermissionRoundTripPinsTheExactArtifactUntilRetryCompletes() =
        runTest {
            val directory = Files.createTempDirectory("installer-permission-artifact").toFile()
            val source = File(directory, "agent-build.apk").apply { writeText("verified attachment") }
            var opens = 0
            try {
                val result =
                    openAttachmentWithInstallerPermission(
                        source = source,
                        mediaType = ANDROID_PACKAGE_MIME,
                        fileName = "agent-build.apk",
                        open = { requestedSource, _, _ ->
                            opens += 1
                            assertTrue(requestedSource.exists())
                            if (opens == 1) {
                                OpenAttachmentResult.InstallPermissionRequired
                            } else {
                                OpenAttachmentResult.Opened
                            }
                        },
                        requestInstallPermission = {
                            AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
                            assertTrue(source.exists())
                            true
                        },
                    )

                assertEquals(OpenAttachmentResult.Opened, result)
                assertEquals(2, opens)
                AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
                assertFalse(source.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun persistedInstallerPermissionHandoffCompletesBeforeRetryingTheExactAttachment() =
        runTest {
            val source = File("agent-build.apk")
            val events = mutableListOf<String>()
            var opens = 0

            val result =
                openAttachmentWithPersistedInstallerPermission(
                    source = source,
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "agent-build.apk",
                    open = { requestedSource, requestedMediaType, requestedFileName ->
                        assertSame(source, requestedSource)
                        assertEquals(ANDROID_PACKAGE_MIME, requestedMediaType)
                        assertEquals("agent-build.apk", requestedFileName)
                        opens += 1
                        events += "open-$opens"
                        if (opens == 1) {
                            OpenAttachmentResult.InstallPermissionRequired
                        } else {
                            OpenAttachmentResult.Opened
                        }
                    },
                    requestInstallPermission = {
                        events += "settings"
                        true
                    },
                    persistence =
                        InstallerPermissionPersistence(
                            claim = AttachmentOpenIntentClaim.Fresh,
                            begin = {
                                events += "begin"
                                true
                            },
                            finish = {
                                events += "finish"
                                true
                            },
                            abandon = { events += "abandon" },
                        ),
                )

            assertEquals(OpenAttachmentResult.Opened, result)
            assertEquals(listOf("open-1", "begin", "settings", "finish", "open-2"), events)
        }

    @Test
    fun recoveredDeniedInstallerPermissionDoesNotReopenSettings() =
        runTest {
            var permissionRequests = 0
            val result =
                openAttachmentWithPersistedInstallerPermission(
                    source = File("agent-build.apk"),
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "agent-build.apk",
                    open = { _, _, _ -> OpenAttachmentResult.InstallPermissionRequired },
                    requestInstallPermission = {
                        permissionRequests += 1
                        false
                    },
                    persistence =
                        InstallerPermissionPersistence(
                            claim = AttachmentOpenIntentClaim.InstallPermissionRecovery,
                            begin = { error("recovery must not begin another Settings handoff") },
                            finish = { error("recovery claim was already consumed") },
                            abandon = { error("no Settings request should be active") },
                        ),
                )

            assertEquals(OpenAttachmentResult.InstallPermissionDenied, result)
            assertEquals(0, permissionRequests)
        }

    @Test
    fun cancelledInstallerSettingsKeepsDurableHandoffForAnotherOwner() =
        runTest {
            var abandoned = false
            val failure =
                runCatching {
                    openAttachmentWithPersistedInstallerPermission(
                        source = File("agent-build.apk"),
                        mediaType = ANDROID_PACKAGE_MIME,
                        fileName = "agent-build.apk",
                        open = { _, _, _ -> OpenAttachmentResult.InstallPermissionRequired },
                        requestInstallPermission = { throw CancellationException("composition replaced") },
                        persistence =
                            InstallerPermissionPersistence(
                                claim = AttachmentOpenIntentClaim.Fresh,
                                begin = { true },
                                finish = { error("cancelled request must not finish") },
                                abandon = { abandoned = true },
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertTrue(abandoned)
        }

    @Test
    fun explicitAutomaticPauseBlocksOnlyNetworkFallbacks() {
        assertFalse(
            shouldMaterializeAttachmentAutomatically(
                mine = false,
                mediaAutoDownloadAllowed = true,
                automaticDownloadsPaused = true,
            ),
        )
        assertFalse(
            shouldMaterializeAttachmentAutomatically(
                mine = true,
                mediaAutoDownloadAllowed = false,
                automaticDownloadsPaused = true,
            ),
        )
        assertTrue(
            shouldMaterializeAttachmentAutomatically(
                mine = true,
                mediaAutoDownloadAllowed = false,
                automaticDownloadsPaused = true,
                hasRetainedPlaintext = true,
            ),
        )
        assertTrue(
            shouldMaterializeAttachmentAutomatically(
                mine = false,
                mediaAutoDownloadAllowed = false,
                automaticDownloadsPaused = true,
                hasCachedAttachment = true,
            ),
        )
        assertTrue(
            shouldMaterializeAttachmentAutomatically(
                mine = true,
                mediaAutoDownloadAllowed = false,
                automaticDownloadsPaused = false,
            ),
        )
    }

    @Test
    fun aParkedDownloadFoundOnEntryResumesAsTheReadersOwn() {
        val restored = AttachmentMaterializationIntent.Idle.afterParkedDownloadFound()
        assertEquals(AttachmentMaterializationIntent.Interactive, restored)
        assertEquals(AttachmentDownloadPriority.Interactive, restored.priority)
        assertTrue(restored.readerRequested)
        assertFalse(
            "a policy grant is not the reader's own download",
            AttachmentMaterializationIntent.Idle.withPolicyAllowed(allowed = true).readerRequested,
        )
        assertEquals(restored, restored.withPolicyAllowed(allowed = false))
    }

    @Test
    fun policyTighteningDoesNotRevokeAutomaticOrInteractiveMaterialization() {
        val automatic = AttachmentMaterializationIntent.Idle.withPolicyAllowed(allowed = true)
        val interactive = automatic.afterInteractiveRequest()
        assertEquals(AttachmentMaterializationIntent.Automatic, automatic.withPolicyAllowed(allowed = false))
        assertEquals(AttachmentMaterializationIntent.Interactive, interactive.withPolicyAllowed(allowed = false))
    }

    @Test
    fun queuedAutomaticCancellationReturnsToIdleUntilPolicyRestarts() {
        val automatic = AttachmentMaterializationIntent.Idle.withPolicyAllowed(allowed = true)
        val idle = automatic.afterProducerCancellation(AutomaticBacklogStoppedException())
        assertEquals(AttachmentMaterializationIntent.Idle, idle)
        assertEquals(AttachmentMaterializationIntent.Idle, idle.withPolicyAllowed(allowed = false))
        assertEquals(AttachmentMaterializationIntent.Automatic, idle.withPolicyAllowed(allowed = true))
    }

    @Test
    fun theReadersOwnCancelReturnsAcceptedWorkToIdle() {
        val cancelled =
            AttachmentMaterializationIntent.Interactive.afterProducerCancellation(
                AttachmentTransferCancelledByUserException(),
            )
        assertEquals(AttachmentMaterializationIntent.Idle, cancelled)
        val wrapped =
            AttachmentMaterializationIntent.Automatic.afterProducerCancellation(
                CancellationException("detached", AttachmentTransferCancelledByUserException()),
            )
        assertEquals(AttachmentMaterializationIntent.Idle, wrapped)
    }

    @Test
    fun ordinaryCompositionCancellationIsStillPropagated() {
        val cancellation = CancellationException("composition disposed")
        val failure =
            runCatching {
                AttachmentMaterializationIntent.Automatic.afterProducerCancellation(cancellation)
            }.exceptionOrNull()
        assertSame(cancellation, failure)
    }

    @Test
    fun unresolvedCacheStateNeverStartsAnAutomaticDownload() {
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.Resolving, true, 12uL, mine = false))
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.Available, true, 12uL, mine = false))
        assertTrue(shouldStartAttachmentDownload(AttachmentTransferState.Remote, true, 12uL, mine = false))
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.Remote, true, 0uL, mine = false))
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.Failed, true, 12uL, mine = false))
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.NotRetained, true, 12uL, mine = false))
    }

    @Test
    fun tapCanJoinAnAutomaticDownloadAlreadyInFlight() {
        assertTrue(canRequestAttachmentOpen(AttachmentTransferState.Resolving, sourceEpoch = 12uL, mine = false))
        assertTrue(canRequestAttachmentOpen(AttachmentTransferState.Downloading, sourceEpoch = 12uL, mine = false))
        assertTrue(canRequestAttachmentOpen(AttachmentTransferState.Available, sourceEpoch = 12uL, mine = false))
        assertFalse(canRequestAttachmentOpen(AttachmentTransferState.Remote, sourceEpoch = 0uL, mine = false))
    }
}
