# ReceivedApkAttachmentOpenIntegrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedApkAttachmentOpenIntegrationTest.kt)

## Invariant

Dispatch-time attachment opening routes `.apk` filenames (regardless of conflicting peer MIME) and APK MIME aliases through archive manifest validation before launching Android's installer on Zapstore and refuses them with `InstallUnsupported` on Play, while split-APK bundle extensions (`.apks`, `.xapk`, `.apkm`) always return `InstallUnsupported` without launching any external handler; navigation changes, missing artifacts and unknown-sources permission gates suppress dispatch. Viewer classification and `.bin` neutralization are exercised by `DocumentViewerClassificationTest` and `AttachmentPresentationTest`.

## Owning primitive or boundary

`ui/conversation/media/AttachmentExternalOpen.kt` (`openAttachmentExternally`, `openAttachmentWithPersistedInstallerPermission`, `androidPackageInstallPermissionIntent`)
