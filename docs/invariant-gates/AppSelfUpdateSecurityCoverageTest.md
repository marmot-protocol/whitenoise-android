# AppSelfUpdateSecurityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateSecurityCoverageTest.kt)

## Invariant

Zapstore self-update asset URLs and every download/redirect hop enforce HTTPS on port 443 with no userinfo and no private/loopback/link-local/unspecified/multicast host literals before OkHttp DNS, with `Proxy.NO_PROXY`, disabled auto-redirects, and safe DNS; self-update installation streams verified APKs through Android's `PackageInstaller` session API with an explicit non-exported receiver, abandons failed sessions, deletes cached APKs immediately, and does not expose `app_updates/` via `file_paths.xml`.

## Owning primitive or boundary

`updates/AppSelfUpdateUrlPolicy.kt`, `updates/AppSelfUpdateDownloader.kt`, `updates/ZapstoreAssetEvents.kt`, `updates/AppSelfUpdateInstaller.kt`, `updates/AppSelfUpdateInstallReceiver.kt`, `updates/ZapstoreAppSelfUpdateFlow.kt`, `app/src/zapstore/AndroidManifest.xml`, `app/src/main/res/xml/file_paths.xml`
