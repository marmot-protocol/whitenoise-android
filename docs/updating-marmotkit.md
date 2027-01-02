# Updating MarmotKit

White Noise Android consumes one immutable MarmotKit Android release archive.
Normal builds never regenerate bindings from a local MDK checkout. Maintainers
update the reviewed pin in `app/src/main/marmotkit/MARMOT_VERSION` only after
MDK has published the corresponding release.

For current procedures, see [manual RC sync](#manual-rc-sync-for-develop),
[Stable promotion](#verify-a-stable-promotion-for-production), and
[consumer validation](#3-validate-the-consumer). The adoption records below
preserve the evidence for individual pins.

### Staging candidate 0.26.0-rc.5

[MDK publishing run 53223653626](https://github.com/marmot-protocol/mdk/actions/runs/53223653626)
built source `6d828cc543de34d9dedb2c2ac5d6a1aef0a3b053` with
[builder `6d828cc5`](https://github.com/marmot-protocol/mdk/blob/6d828cc543de34d9dedb2c2ac5d6a1aef0a3b053/.github/workflows/bindings.yaml).
The [Android ZIP](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164856698831)
has SHA-256 `d586a8b6f6bca79523a0405a1e8338479a790b45f100e99d4e016f7424df9dba`.
All five input jobs report the same source, builder and enabled features.
The three Kotlin files and four native libraries match the published ZIP
byte for byte. The manifest omits the feature field, so the manifest
feature check remains unverified.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164853324998) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164853325058) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164853325069) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164853325037) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/53223653626/job/164853325136) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [feature script](https://github.com/marmot-protocol/mdk/blob/6d828cc543de34d9dedb2c2ac5d6a1aef0a3b053/crates/marmot-uniffi/binding-features.sh#L1-L10)
maps the flags to `otlp-export`, `product-analytics-export` and
`app-performance-telemetry` for [Kotlin and native builds](https://github.com/marmot-protocol/mdk/blob/6d828cc543de34d9dedb2c2ac5d6a1aef0a3b053/crates/marmot-uniffi/kotlin-bindings.sh#L242-L281).

[RC4 to RC5](https://github.com/marmot-protocol/mdk/compare/ebf4b7f82a86a304f9963437c0f524f1788073a4...6d828cc543de34d9dedb2c2ac5d6a1aef0a3b053)
adds a decision before a linked device can create a rejoin invitation.
Chat info shows Confirm repair and Cancel for `AWAITING_GRANT_CONFIRMATION`.
The app calls `confirmSiblingChatResync` or `cancelSiblingChatResync` for the
current offer. Confirming does not accept a subsequent invitation. A
`CANCELLED` repair can be requested again. See [GRP-078](manual-release-testing/cases/GRP-078.md).

Account migrations 0278 and 0279 store active grants and pending consent.
Migration 0280 adds recovery coverage indexes. Upgrade every process that
opens the account database together. Follow [INT-010](manual-release-testing/cases/INT-010.md)
and do not downgrade the migrated database.

### Staging candidate 0.26.0-rc.4

[MDK publishing run 53063596176](https://github.com/marmot-protocol/mdk/actions/runs/53063596176)
built source `ebf4b7f82a86a304f9963437c0f524f1788073a4` with
[builder `069be815`](https://github.com/marmot-protocol/mdk/blob/069be8150ad8796a40c745e40a0caca65d985950/.github/workflows/bindings.yaml).
The [Android ZIP](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164351525253)
has SHA-256 `615cc20d6aa1d5014c157c02ca510f4f125af6e5fb7b23a028d2e5ecf673c61c`.
All five input jobs report the same source, builder and enabled features.
The three Kotlin files and four native libraries match the published ZIP
byte for byte. The manifest omits the feature field, so the manifest
feature check remains unverified.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164347530612) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164347530641) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164347530622) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164347530590) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/53063596176/job/164347530607) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [feature script](https://github.com/marmot-protocol/mdk/blob/069be8150ad8796a40c745e40a0caca65d985950/crates/marmot-uniffi/binding-features.sh#L1-L10)
maps the flags to `otlp-export`, `product-analytics-export` and
`app-performance-telemetry` for [Kotlin and native builds](https://github.com/marmot-protocol/mdk/blob/069be8150ad8796a40c745e40a0caca65d985950/crates/marmot-uniffi/kotlin-bindings.sh#L242-L281).

[RC3 to RC4](https://github.com/marmot-protocol/mdk/compare/019889c2795b8a66b5365591c5188362134eb956...ebf4b7f82a86a304f9963437c0f524f1788073a4)
adds `MediaFileTransferControlFfi.progress()`, `MediaFileTransferProgressFfi`
and `MediaFileTransferPhaseFfi`. Chat repair now reports uncertain delivery
through `deliveryUnverified` even when it lists no missing message IDs.
Android shows the existing warning in either case. Both devices need RC4
for the new repair protocol. See [GRP-078](manual-release-testing/cases/GRP-078.md).

Account migration 0276 indexes attachment age and 0277 clears incompatible
repair sessions. SQLCipher switches from OpenSSL to a Rust provider with the
same file format. Packaged builds use `panic = "abort"`, so a Rust panic
ends the process. See [INT-010](manual-release-testing/cases/INT-010.md) for
the in-place upgrade checks.

### Staging candidate 0.26.0-rc.3

[MDK publishing run 52871529138](https://github.com/marmot-protocol/mdk/actions/runs/52871529138)
built source `019889c2795b8a66b5365591c5188362134eb956` with
[builder `495e5786`](https://github.com/marmot-protocol/mdk/blob/495e5786ef018e5ae3a513b9e1561809a44d5827/.github/workflows/bindings.yaml).
The [Android ZIP](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163726489137)
has SHA-256 `d6db09eeede098539a5f78fb3995bc7cd4f86246014d58f36d8c16ad62a3b7d7`.
Feature selection is builder-verified from the job logs below. The manifest
omits the feature field, so the manifest feature check remains unverified.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163717184468) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163717184469) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163717184478) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163717184594) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/52871529138/job/163717184718) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [workflow defaults](https://github.com/marmot-protocol/mdk/blob/495e5786ef018e5ae3a513b9e1561809a44d5827/.github/workflows/bindings.yaml#L56-L58)
enable all three flags. The [Android matrix](https://github.com/marmot-protocol/mdk/blob/495e5786ef018e5ae3a513b9e1561809a44d5827/.github/workflows/bindings.yaml#L619-L724)
takes the performance flag from metadata. The [feature script](https://github.com/marmot-protocol/mdk/blob/495e5786ef018e5ae3a513b9e1561809a44d5827/crates/marmot-uniffi/binding-features.sh#L1-L15)
maps these flags to the Cargo features `otlp-export`, `product-analytics-export`
and `app-performance-telemetry` used for [Kotlin and native builds](https://github.com/marmot-protocol/mdk/blob/495e5786ef018e5ae3a513b9e1561809a44d5827/crates/marmot-uniffi/kotlin-bindings.sh#L225-L263).

[RC2 to RC3](https://github.com/marmot-protocol/mdk/compare/765e273844ea85c8d5568813fb62a35ef720749e...019889c2795b8a66b5365591c5188362134eb956)
adds `requestExplicitAvatarAssets`, `requestSiblingChatResync`, three sibling
recovery types and an optional sibling status on group recovery. Android
uses the explicit command only for the selected picture on a tap. Ordinary
requests let MDK apply its current relationship and network policy.
Chat info uses `requestSiblingChatResync` for Repair from another device and
shows the sibling status; MDK alone schedules automatic attempts. See
[GRP-078](manual-release-testing/cases/GRP-078.md).
Account migrations 0272–0275 add durable avatar approvals, linked-device
recovery and a retry for earlier restricted picture refusals. See
[INT-010](manual-release-testing/cases/INT-010.md) for the upgrade and
[CHL-017](manual-release-testing/cases/CHL-017.md) for avatar behavior.

### Staging candidate 0.26.0-rc.2

[MDK publishing run 52647121283](https://github.com/marmot-protocol/mdk/actions/runs/52647121283)
built source `765e273844ea85c8d5568813fb62a35ef720749e` with
[builder `b199aad1`](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/.github/workflows/bindings.yaml).
The [Android ZIP](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162977768471)
has SHA-256 `0b597726d4ddbefbc99a54bab933380b6c3abd26c698f79adeee634b632ececd`.
Feature selection is builder-verified from the job logs below. The manifest
omits the feature field, so the manifest feature check remains unverified.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162969051671) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162969051624) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162969051683) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162969051722) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/52647121283/job/162969051639) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [workflow](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/.github/workflows/bindings.yaml#L212-L216)
passes the performance flag through metadata when the source declares it.
The [Android matrix](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/.github/workflows/bindings.yaml#L619-L721)
uses that value for both Kotlin and native jobs. The other two flags come
from the workflow defaults. The [feature script](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/crates/marmot-uniffi/binding-features.sh#L1-L10)
maps those inputs to `otlp-export`, `product-analytics-export` and
`app-performance-telemetry`. The [Kotlin build](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/crates/marmot-uniffi/kotlin-bindings.sh#L225)
and [native builds](https://github.com/marmot-protocol/mdk/blob/b199aad1cdf487c7ff34678d907613cc19724887/crates/marmot-uniffi/kotlin-bindings.sh#L260-L263)
pass all three to Cargo.

[The RC1 to RC2 comparison](https://github.com/marmot-protocol/mdk/compare/70ccdbd304c0880f04a88f08982974a2f4b3c8dd...765e273844ea85c8d5568813fb62a35ef720749e)
requires no Android binding changes. Account migration 0270 tracks activity
from other accounts. Migration 0271 records local group mutations and treats
existing groups as having prior mutations so recovery cannot silently replace
unknown history. Shared and account cache schemas stay at 9 and 7.
Use [INT-010](manual-release-testing/cases/INT-010.md) to check the upgrade
from account schema 269 to 271 and verify that neither migration runs twice.

### Staging candidate 0.26.0-rc.1

[MDK publishing run 52419061744](https://github.com/marmot-protocol/mdk/actions/runs/52419061744)
built source `70ccdbd304c0880f04a88f08982974a2f4b3c8dd` with
[builder `1aeb8a40`](https://github.com/marmot-protocol/mdk/blob/1aeb8a40fc0096761481967724bbd97c7026f661/.github/workflows/bindings.yaml).
The [Android ZIP](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162195488840)
has SHA-256 `4f32a1fb2716753a7cb9b64fccad16a6cfa9b66f96112db5f427ee1d0a4aa3b7`.
The manifest omits the feature field. Each job below records the effective build flags.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162186302712) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162186302523) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162186302555) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162186302560) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/52419061744/job/162186302544) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

[Android’s RC6 to RC1 comparison](https://github.com/marmot-protocol/mdk/compare/92218ec792fb602e07b869f4dd97d23fea2f255e...70ccdbd304c0880f04a88f08982974a2f4b3c8dd)
keeps the account, shared and account cache schemas at 269, 9 and 7 respectively.
The new group catch-up and thread reply context APIs require no caller changes.
The `download_media` checksum changes from 47194 to 13594. A pending invitation
can now yield `MediaUnfetchable`. [INT-010](manual-release-testing/cases/INT-010.md)
checks the same attachment after acceptance and two cold starts.

#### Pending invitation download check

The Pixel check used a local instrumentation probe (`RcOneTest.reopen`) in
`dev.ipf.whitenoise.android.qualification`. The steps below reproduce the download part.
The probe also checked history, Android’s retry policy and the document handoff.
The [standard fixture](../app/src/androidTest/java/dev/ipf/whitenoise/android/qualification/MarmotUpgradeFixtureTest.kt#L173-L191)
accepts its first invite before uploading. Use a separate group for this check.

In each phase, use [`upgradeFixtureRuntime(context, root, relay, blobPort)`](../app/src/androidTest/java/dev/ipf/whitenoise/android/qualification/UpgradeFixtureRuntime.kt)
with the target context, the same isolated fixture directory, loopback WebSocket
URL and blob port string. Keep both servers running. Call `runtime.start()` and
close with `runtime.shutdownAndClose()` in `finally`. Regenerate the same expected
bytes each time with `val bytes = "Migration 6555 text content.\n".repeat(127).toByteArray()`.

**Seed on RC6.** Use two test identities. Wait for the invitation before sending.

```kotlin
val sender = runtime.createIdentity(listOf(relay), listOf(relay))
val receiver = runtime.createIdentity(listOf(relay), listOf(relay))
val groupIdHex = runtime.createQualificationGroup(
    sender.label, "Pending", listOf(receiver.accountIdHex), null,
)
withTimeout(30_000L) {
    while (runtime.chatListRow(receiver.label, groupIdHex)?.pendingConfirmation != true) delay(200)
}
val document = MediaUploadAttachmentRequestFfi("qualification.txt", "text/plain", bytes, null, null)
val upload = runtime.uploadMedia(
    sender.label, groupIdHex,
    MediaUploadRequestFfi(listOf(document), null, send = true, blossomServer = "http://127.0.0.1:$blobPort"),
)
```

Save `receiver.label`, `groupIdHex`, `requireNotNull(upload.sent).messageIds.single()`
and `upload.attachments.single().reference.upgradeReceipt()` in the fixture’s private
storage. Close the runtime and update the APK in place.

**Open on RC1.** Restore the first three values as `receiverLabel`, `groupIdHex`
and `messageIdHex`. Convert the saved JSON to `reference` with
[`upgradeMediaReference()`](../app/src/androidTest/java/dev/ipf/whitenoise/android/qualification/UpgradeMediaReceipt.kt).
Check the pending state before making the first call.

```kotlin
check(runtime.chatListRow(receiverLabel, groupIdHex)?.pendingConfirmation == true)
val failure = runCatching {
    runtime.downloadMedia(receiverLabel, groupIdHex, messageIdHex, reference)
}.exceptionOrNull()
check(failure is MarmotKitException.MediaUnfetchable)
dev.ipf.whitenoise.android.state.retryIdempotentRuntimeMutation {
    runtime.acceptGroupInvite(receiverLabel, groupIdHex)
}
```

Poll `runtime.attachmentHistoryPage(receiverLabel, groupIdHex, 100u, null)`
for up to 30 seconds. On an `AttachmentPageReadFfi.Page`, match the entry by
`messageIdHex` and build `target` with
`AttachmentLocalTargetFfi(entry.messageIdHex, entry.sourceMessageIdHex, 0u)`.
Close each page’s next cursor and version as in the
[fixture’s lookup](../app/src/androidTest/java/dev/ipf/whitenoise/android/qualification/MarmotUpgradeFixtureTest.kt#L254-L274).
Repeat the download and request retention only on the first accepted open.

```kotlin
val received = runtime.downloadMedia(receiverLabel, groupIdHex, messageIdHex, reference)
check(received.plaintext.contentEquals(bytes))
runtime.requestExplicitAttachment(receiverLabel, groupIdHex, target)
```

Poll `runtime.attachmentLocalAssets(receiverLabel, groupIdHex, listOf(target)).single()`
until its `reference` is available. On each of two cold starts, repeat the history
lookup and require a local asset without downloading again. In each phase check
`asset.byteCount == bytes.size.toULong()` and set `localRef = requireNotNull(asset.reference)`.
Read the retained bytes
with `runtime.readAttachmentAsset(receiverLabel, localRef, 0uL, bytes.size.toUInt()).bytes`.
Compare them with `bytes` and open the document each time.

### Staging candidate 0.24.0-rc.5

[MDK publishing run 50079908477](https://github.com/marmot-protocol/mdk/actions/runs/50079908477)
built source `1a8faa788863f5126be9c54984cfcb9bc1b9d4d4` with
[`bindings.yaml`](https://github.com/marmot-protocol/mdk/blob/c3ed61928f9c4408fcb8971bcb54fbcbb6098e10/.github/workflows/bindings.yaml).
The manifest records builder `c3ed61928f9c4408fcb8971bcb54fbcbb6098e10` and the source above. The Android ZIP SHA-256 is
`22e3e2966bc94d634def8455ebfe63ea810fb4b82725c5c56cfd78bf74b8e5d4`.
Its manifest omits the feature field, so the field itself remains unverified.
These are the effective environment entries from each build job.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/50079908477/job/154505557676) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/50079908477/job/154505557801) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/50079908477/job/154505557844) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/50079908477/job/154505558134) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/50079908477/job/154505558043) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

[RC4 to RC5](https://github.com/marmot-protocol/mdk/compare/fb539402371754e689f7c68ce8a9632dc8a1f063...1a8faa788863f5126be9c54984cfcb9bc1b9d4d4)
keeps account schema 264 and the Android API signatures unchanged. Only the artifact and
source identifiers differ in the signature files. No Android call-site changes are required.
The [integration notes](https://github.com/marmot-protocol/mdk/blob/7226ae1fff38e5d2fd4bb65ab72cf0ca182d4bea/rc/integration-notes.md)
cover the full release since 0.23.0. Retain the White Noise push defaults. Follow
[INT-010](manual-release-testing/cases/INT-010.md) for the populated upgrade and recovery checks.

### Staging candidate 0.24.0-rc.4

[MDK publishing run 49986510361](https://github.com/marmot-protocol/mdk/actions/runs/49986510361)
built source `fb539402371754e689f7c68ce8a9632dc8a1f063` with
[`bindings.yaml`](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/.github/workflows/bindings.yaml).
The builder and packaged source both resolve to that commit. The Android ZIP SHA-256 is
`8beca98b6b56a1dbcb53408911da5cc6f4609b638a995e32c774dd3edf4cd8ba`.
Its manifest omits the feature field, so the field itself remains unverified.
These are the effective environment entries from each build job.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/49986510361/job/154156274408) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/49986510361/job/154156274523) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/49986510361/job/154156274514) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/49986510361/job/154156274550) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/49986510361/job/154156274467) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [Android matrix](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/.github/workflows/bindings.yaml#L627-L632)
inherits OTLP and product analytics and sets performance telemetry from
[the metadata output](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/.github/workflows/bindings.yaml#L215),
which resolved to `1`. The [build step](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/.github/workflows/bindings.yaml#L733-L735)
runs [`kotlin-bindings.sh`](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/crates/marmot-uniffi/kotlin-bindings.sh#L53)
and [`binding-features.sh`](https://github.com/marmot-protocol/mdk/blob/fb539402371754e689f7c68ce8a9632dc8a1f063/crates/marmot-uniffi/binding-features.sh#L1-L10),
enabling Cargo features `otlp-export`, `product-analytics-export` and `app-performance-telemetry`.
Keep the White Noise deployment defaults for push registration. Follow the
[integration notes](https://github.com/marmot-protocol/mdk/blob/a340651399d7b1a25422411a54e188608775f061/rc/integration-notes.md);
RC3 to RC4 adds no new database migrations (staying on account schema 264) or UniFFI API changes
and preserves adopted accounts on external-signer login failure. Back up populated data and upgrade
all readers together. Keep the backup for rollback. Opening an upgraded database with an older build is unsupported.

### Staging candidate 0.24.0-rc.3

[MDK publishing run 49952112251](https://github.com/marmot-protocol/mdk/actions/runs/49952112251)
built source `c37e9224934cd1d7e55ad93d464da12dc7e66e89` with
[`bindings.yaml`](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/.github/workflows/bindings.yaml).
The builder and packaged source both resolve to that commit. The Android ZIP SHA-256 is
`8d8ccfe82392df022f149663b7905ee4f6ac540e14706c1f05c0830aec522646`.
Its manifest omits the feature field, so the field itself remains unverified.
These are the effective environment entries from each build job.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/49952112251/job/154076425395) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/49952112251/job/154076425403) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/49952112251/job/154076425370) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/49952112251/job/154076425333) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/49952112251/job/154076425648) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [Android matrix](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/.github/workflows/bindings.yaml#L627-L632)
inherits OTLP and product analytics and sets performance telemetry from
[the metadata output](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/.github/workflows/bindings.yaml#L215),
which resolved to `1`. The [build step](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/.github/workflows/bindings.yaml#L733-L735)
runs [`kotlin-bindings.sh`](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/crates/marmot-uniffi/kotlin-bindings.sh#L53)
and [`binding-features.sh`](https://github.com/marmot-protocol/mdk/blob/c37e9224934cd1d7e55ad93d464da12dc7e66e89/crates/marmot-uniffi/binding-features.sh#L1-L10),
enabling Cargo features `otlp-export`, `product-analytics-export` and `app-performance-telemetry`.
Keep the White Noise deployment defaults for push registration. Follow the
[integration notes](https://github.com/marmot-protocol/mdk/blob/f2e9d43b26b5497c3acf5244e75be46e9baed84c/rc/integration-notes.md)
for account migrations 0261–0264. Back up populated RC2 data and upgrade all readers together.
Keep the backup for rollback. Opening an upgraded database with an older build is unsupported.

### Staging candidate 0.24.0-rc.2

[MDK publishing run 49378051895](https://github.com/marmot-protocol/mdk/actions/runs/49378051895)
built source `85c28171fdf7afa8d31d0e202822f8e5447d1e56` with
[`bindings.yaml`](https://github.com/marmot-protocol/mdk/blob/85c28171fdf7afa8d31d0e202822f8e5447d1e56/.github/workflows/bindings.yaml).
The builder and packaged source both resolve to that commit. The Android ZIP SHA-256 is
`65c1a84848d0aab819dd82ca41a0ab0d3f8d9a49522cba42c8ec632d58c02dfb`.
Its manifest omits the feature field, so the field itself remains unverified.
These are the effective environment entries from each build job.

| Android input | OTLP | Product analytics | Performance |
| --- | --- | --- | --- |
| [Kotlin](https://github.com/marmot-protocol/mdk/actions/runs/49378051895/job/152102998410) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86_64](https://github.com/marmot-protocol/mdk/actions/runs/49378051895/job/152102998428) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/49378051895/job/152102998459) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [x86](https://github.com/marmot-protocol/mdk/actions/runs/49378051895/job/152102998480) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |
| [armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/49378051895/job/152102998593) | `OTLP_EXPORT: 1` | `PRODUCT_ANALYTICS_EXPORT: 1` | `APP_PERFORMANCE_TELEMETRY: 1` |

The [Android matrix](https://github.com/marmot-protocol/mdk/blob/85c28171fdf7afa8d31d0e202822f8e5447d1e56/.github/workflows/bindings.yaml#L626-L646)
inherits OTLP and product analytics. It overrides performance telemetry with
[the metadata output](https://github.com/marmot-protocol/mdk/blob/85c28171fdf7afa8d31d0e202822f8e5447d1e56/.github/workflows/bindings.yaml#L212-L220),
which resolved to `1`. The [build step](https://github.com/marmot-protocol/mdk/blob/85c28171fdf7afa8d31d0e202822f8e5447d1e56/.github/workflows/bindings.yaml#L724-L736)
keeps those settings for both generation and native builds. At this builder revision,
[`kotlin-bindings.sh`](https://github.com/marmot-protocol/mdk/blob/85c28171fdf7afa8d31d0e202822f8e5447d1e56/crates/marmot-uniffi/kotlin-bindings.sh#L55-L65)
enables the Cargo features `otlp-export`, `product-analytics-export` and `app-performance-telemetry`.
Keep the White Noise deployment defaults for push registration. Follow the
[integration notes](https://github.com/marmot-protocol/mdk/blob/1e07f9b929b6c1144ebe1477f122292e7a9e9cbc/rc/integration-notes.md)
for account migrations 0258–0260. Back up the populated RC1 data and upgrade all readers together.
Keep the backup for rollback. Opening an upgraded database with an older build is unsupported.

### Earlier pins

The [official 0.19.0 adoption](marmotkit-0.19.0.md) records Android's pin and
consumer changes. The [official 0.18.0 adoption](marmotkit-0.18.0.md) records the
populated upgrade baseline.

For Android develop and internal staging, the
[0.20.0-rc.4 staging decision](#android-0200-rc4-staging-decision) records the
pin and maintainer waiver for the known silent-relay recovery failure. The
[RC2 qualification](marmotkit-0.20.0-rc.2.md) and November
[25](marmotkit-nightly-20261125.md) and [26](marmotkit-nightly-20261126.md)
nightly records cover the agent integration and earlier recovery results.

The [official 0.17.0 adoption](marmotkit-0.17.0.md), the
[official 0.16.0 adoption](marmotkit-0.16.0.md), the
[official 0.15.0 release](marmotkit-0.15.0.md), the
[November 9 nightly](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.15.0-nightly.20261109),
[8 November nightly](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.15.0-nightly.20261108),
[6 November nightly](marmotkit-nightly-20261106.md),
[5 November nightly](marmotkit-nightly-20261105.md),
[4 November nightly](marmotkit-nightly-20261104.md),
[2 November nightly](marmotkit-nightly-20261102.md),
[30 October nightly](marmotkit-nightly-20261030.md) and the
[official 0.14.0 adoption](marmotkit-0.14.0.md) are historical.

## Markdown timestamps

The Android timestamp renderer consumes `MarkdownInlineFfi.Timestamp` and
`MarkdownTimestampStyleFfi` from [MDK #2214](https://github.com/marmot-protocol/mdk/pull/2214),
reviewed at `2336afda22f6100ecb76916bf187cb9c311d3c8d` and merged as `f8b5552e`.
Every MarmotKit snapshot from `marmotkit-snapshot-7692e26649193bd0bfba5f6a425a80b7c2e8f502`
onward contains these types. Do not regenerate or hand-edit bindings or parse
timestamps in Kotlin.

The host formats signed Unix seconds with the current local calendar and locale;
Android ICU supplies localized relative labels. Only relative projections run a
refresh clock: it wakes at the next label boundary (at most hourly), only while the
screen is started, and catches up on restart. Timezone, time and locale broadcasts
invalidate every label and restart that clock, so a corrected wall clock never
leaves a seconds label waiting out an older, longer wait.
Native clock icons and each token's own text range carry hover/tap disclosure.
A linked label keeps navigation while its clock opens disclosure. Message state
retains only canonical typed nodes. Tap disclosure, hover and an in-progress press
survive relative label refreshes; disclosure and hover close when their token leaves
the content.
Calendar values outside `java.time`'s range
remain visible as their exact canonical token rather than wrapping or crashing.

`MarkdownTimestampText` uses the caller's inline artwork map when one is supplied.
Chat previews combine built-in emoji with attachment icons; reply previews keep
the quoted message's emoji map instead of inheriting the containing message's map.

## Group-change admission, recipient lookups and storage parks

Snapshot `88d1683e` adds typed outcomes that Android must not collapse into generic failures (#3289):

- `GroupCatchingUp` and `GroupCommitUndelivered` refuse group changes advisorily. Route every guarded binding
  call through `runGroupChange`, which asks the user, calls the matching `acknowledge…` for one attempt and
  retries. The group's commit lock is released while the user decides, because sends take it too.
  `GroupChangeAdmissionCoverageTest` lists the guarded methods; extend it when MDK guards another.
- `DirectoryLookupIncomplete` means nothing is known to be missing: offer Retry and keep the selection. A
  `MissingKeyPackage` with reason `OBSOLETE_ONLY` asks the recipient to update; only `NOT_FOUND` is missing setup.
- `STORAGE_BLOCKED` keeps the checkpoint and readmits on free space or Retry. Present it as a storage problem,
  never as a retry timer or an ordinary failure.
- `InvalidEditTarget` restores the original text; retrying such an edit can never succeed.

### Recovery qualification

`MarmotKitRecoveryQualificationTest` checks actual decrypted messages against a
loopback relay that clamps queries to 500 events and either refuses or silently
ignores history comparison.
The recovery test and the stale upload retry phase send media for new groups,
including large invite trees, to a loopback media server because the campaign
blocks public servers.
The October 22 nightly includes MDK #2513's fixes for
[#2375](https://github.com/marmot-protocol/mdk/issues/2375) and
[#2381](https://github.com/marmot-protocol/mdk/issues/2381). All seven cases must
execute: no ignored recovery case can satisfy adoption.

The late-commit case waits out the five-minute Welcome allowance and checks
that the receiver has a real epoch gap before restarting it. The default
fixture still serves no NIP-11 document. It publishes the commit after a
bounded history read covering its timestamp returns at least two events.
That first complete page lets MDK measure a lower bound on the relay’s
capacity. The fixture then marks the late-commit page incomplete with
NIP-67 `more` until the receiver requests a comparison for that group
and second. This keeps count-only recovery from bypassing the comparison.
Use `-e partialCommit immediate` to probe a relay that returns partial
pages from the start and can stall on an earlier second. Use
`-e partialCommit false` for the unforced count-only path. To reproduce the additional case of
a relay advertising NIP-77 and then ignoring the handshake, run that case with
`-e advertiseComparison true -e comparison ignore`. Keep this result separate
from the default recovery matrix.

The populated campaign builds the reviewed Android master revision
(`c0f475b9`, set in `scripts/build-mdk-qualification.sh`) and the candidate with one
disposable signer and isolated `.mdkqualification` package, once with audit sharing
enabled and once declined. It fails closed unless the baseline pins MarmotKit
0.19.0 from MDK source `3fce9546`. Qualification
sources must compile against both runtimes: when a MarmotKit type differs, keep the
candidate's form in the qualification package and the baseline's form under
`scripts/mdk-baseline-overlay/` as `<File>.kt.txt`, which the staging script copies
over the candidate file in the baseline checkout. No source differs for the current
pair, so the directory holds no overlay. Dispatch once on the candidate
branch and reuse a matching active run:

```bash
gh workflow run android-instrumented.yml --repo marmot-protocol/whitenoise-android \
  --ref <candidate-branch> -f mdk_qualification=true
```

It seeds two accounts, history, retained attachments, a pending upload and cached
avatars through MDK. Upgrade and cold restart must preserve their original bytes
with acquisition disabled, and normal MainActivity must open usable retained
chats. Separate phases send the baseline's original pending upload unchanged,
restart again and recover corrupt/lost disposable media. Every baseline from the November 8 nightly onward
supplies upload branch identity, which the private fixture receipt must
retain. A deliberately stripped copy must be refused as stale, while the complete
reference must send successfully. The historical November 2-to-4 pair instead
required a fresh upload because its baseline had no branch identity. Both recovery
modes require all seven named cases, including the formerly ignored single-sender
and long-offline replays.
Avatar seeding uses an immutable public HTTPS image with a checked SHA-256,
respecting MDK's URL validation. Before the first candidate launch, the runner
blocks public IPv4 and IPv6 egress for only the disposable app's UID, while
retaining loopback access to its relay/blob fixtures. It verifies those rules
before upgrade and after cold reads so avatar refetch cannot hide migration loss.
Recovery and stale upload retry never run without the network block. The runner
applies the block if seeding fails and leaves both unexecuted if it cannot.
The Android healthy-receive test covers local deletion and restart; MDK's
exact-source composed tests separately cover hydration quarantine and
send-before-drain ordering. Keep those evidence boundaries explicit.

The package disables background boot/job entry points so no preflight migrates
its root before measurement. The encrypted synthetic root stays private on the
runner; artifacts retain its digest, APK/native/signer provenance, storage states,
UI observations and test outcomes. A failed baseline prevents upgrade claims.
Current master already stores completed attachments in files; the old 0113
SQL-body compaction/fault campaign and its byte-pinned hooks do not apply to this
upgrade pair. Its historical evidence remains in the October 21 record.

A disposable debug-signed pair is not proof for a trusted preview APK. Request a
preview only for a concrete handoff/debugging need, then separately qualify the
exact signed APK under [CI policy](ci-request-policy.md). Never use a physical
installation, clear data, downgrade or rewrite migration records for this campaign.

For the historical October 22-to-23 pair, migration 0116 adds retention metadata and a separate
versioned SQLCipher rekey changes the database key presentation. The shared
baseline fixture also seeds an explicitly removed disposable attachment and
records private salt digests. Candidate-only `MarmotKeyMigrationQualificationTest`
requires Forever defaults, preserved removal and salts, and no unfinished key
migration markers after upgrade and cold restart. Its source stays outside the
baseline fixture overlay because the previous bindings lack the new getter.
Retain passing exact-source MDK interrupted-rekey, failed-rekey, WAL process-death
and external-signer recovery results separately from these Android observations.
The official 0.14.0 pair starts after that schema/key transition; the same
assertions now prove retained-data reopening, not a fresh rekey. No new storage
migration is introduced relative to the October 23 nightly. Physical app-performance
evidence remains separate from hosted qualification; phone testing is paused.

### Android 0.20.0-rc.4 staging decision

On November 28, 2026, the maintainer waived
`healthyAccountReceivesAfterLocalDeletionAndRestart` only when the relay
silently ignores history comparison, for MarmotKit `0.20.0-rc.4`
(`07567caf0814fa0f5688c5da83a7209f94c71e03`) on Android `develop` and internal
staging. The [qualification run](https://github.com/marmot-protocol/whitenoise-android/actions/runs/46127170756)
on Android commit `a7f6835f55` missed the first incoming message with audit on
and off. The retained-data upgrade, cold restart and all seven cases with an
explicit comparison refusal passed in both modes. Track the missed message in
[MDK #3643](https://github.com/marmot-protocol/mdk/issues/3643). Required review
and CI still apply. Production and later pins require their own qualification.

### Android 0.20.0-rc.5 staging decision

On November 29, 2026, the maintainer waived
`healthyAccountReceivesAfterLocalDeletionAndRestart` only with audit enabled
and a relay that silently ignores history comparison, for MarmotKit
`0.20.0-rc.5` (`1b5dbc47111a046752daa1cfa20da724768af63b`) on Android `develop`
and internal staging. The [qualification run](https://github.com/marmot-protocol/whitenoise-android/actions/runs/46284284568)
on Android commit `20d9bcf059` passed the populated upgrade and cold restart
with audit enabled and declined. All seven recovery cases passed with audit
declined in both relay modes and with audit enabled when the relay explicitly
refused comparison. The silent-relay case reproduced
[MDK #3643](https://github.com/marmot-protocol/mdk/issues/3643) with audit enabled.
Required review and CI still apply. Production and later pins require their own
qualification.

### Android 0.20.0-rc.6 staging decision

On November 30, 2026, the maintainer approved a staging waiver for
MarmotKit `0.20.0-rc.6` (`4de77e1ede51a6e2a86c66b73b87b50507f66b8d`) on
Android `develop` and internal staging. It covers a missed first incoming
message in `healthyAccountReceivesAfterLocalDeletionAndRestart` only when
the relay silently ignores history comparison, in either audit setting.
Track that behavior in [MDK #3643](https://github.com/marmot-protocol/mdk/issues/3643).

Complete and record both audit settings in the
[RC6 qualification run](https://github.com/marmot-protocol/whitenoise-android/actions/runs/46413661032)
on Android commit `de34221009`. The populated upgrade, cold restart, the
explicit-refusal cases and all other recovery cases still require passing
results. Required review and CI still apply. Production and later pins
require their own qualification.

## 1. Select and inspect the release

### Manual RC sync for develop

Run the following from a clean MarmotKit pin on a branch based on
`origin/develop`:

```bash
git fetch origin develop
git switch -c chore/marmotkit-rc origin/develop
just sync-rc
```

This previews the proposed pin diff and prints the release impact and links to
the signature delta and integration notes. It reads the published `rc-meta` manifest,
checks the Android ZIP against both published SHA-256 values, validates the
bundle, and derives the Kotlin API counts from that ZIP. If the pin already
matches the published RC, it reports that and exits.

Review the UniFFI changes and storage migrations before applying the update with
`python3 scripts/sync_marmotkit_rc.py --apply <reviewed RC version>`. Preview the
new version if the published RC has advanced. When the ZIP manifest has no
feature list, verify the exact source and builder and the effective feature
flags for every ABI using the publishing run printed by the command. Keep the
evidence with the pin PR and add `--verified-features` to the apply command.
Open the pin PR against `develop`, adapt Android callers as needed and get fresh
Android CI. Production on `master` requires a Stable pin.

For a new artifact version, add or update the `INT-010` upgrade instructions
with a `For MarmotKit <artifact-id>, ...` entry for that candidate. The coverage
map stays anchored to the `artifact-id` field and continues to reference `INT-010`.

### Verify a Stable promotion for production

Choose the soaked `develop` commit (or `staging/*` tag) that was tested. Once MDK
promotes that RC to Stable, run `just promote-stable` on your `release/YYYY.MM.DD`
branch (add `--create-staging-tag` if the `develop` base commit has no `staging/*`
bookmark tag yet, then `--apply` after reviewing the diff):

```bash
just promote-stable --create-staging-tag
just promote-stable --create-staging-tag --apply
```

This verifies MDK's signed `rc-meta` promotion evidence, updates `MARMOT_VERSION`
to the Stable Android bundle, and writes `app/src/main/marmotkit/STABLE_PROMOTION.json`
with these fields:

```json
{
  "staging_tag": "staging/2026.11.28-1910",
  "staging_commit": "<full Android commit SHA that the staging tag points to>",
  "mdk_meta_commit": "<full rc-meta commit SHA from MDK's Stable promotion summary>"
}
```

CI checks Stable pins on `develop` and `master`. The hosted workflow validates
the Stable pin format before loading signing files. Hosted and local production
builds verify the public promotion evidence once through `scripts/release.sh`
before Gradle runs. The check reads that exact verified
revision of `stable/latest.json` on MDK's `rc-meta` history. It verifies that the recorded
tag still points to a commit from `develop` and that its RC version and MDK
source match the promotion. A separate MDK release commit must have the tested
source as its only parent. Both Android ZIP digests must match the published
RC and Stable records. Keep the selection with the pin so production rebuilds use
the same evidence after MDK publishes a newer Stable release.

Before building production locally with a promoted pin, fetch the staging tag
and `origin/develop` (`git fetch origin develop --tags`). The check reads MDK's
public promotion evidence even when the MarmotKit ZIP is already cached.

### Inspect a release by hand

Prefer a formal `marmotkit-v<version>` release. Record its exact tag, asset URL,
and MDK source SHA. Download the Android ZIP and calculate its SHA-256:

```bash
curl --fail --location --retry 3 \
  --output /tmp/marmotkit-android.zip \
  https://github.com/marmot-protocol/mdk/releases/download/<tag>/<asset>.zip
shasum -a 256 /tmp/marmotkit-android.zip
unzip -p /tmp/marmotkit-android.zip '<archive-root>/manifest.json'
```

Confirm that the manifest's release identifier, tag, `source_sha`, workspace
version, Android API and expected files match the release being reviewed. If the
manifest enumerates features, require an exact match with the lock selection.

When feature enumeration is absent, stop the pin update until equivalent
builder-side provenance is retained: the successful publishing run must resolve
the same immutable source and builder commits as the archive, and its Android
build logs must show the effective feature inputs for every ABI. Inspect the
workflow and build script at that exact builder commit, including any step-level
overrides, and trace those inputs to the native Cargo feature flags. Retain the
run, source links, relevant log excerpts and verified asset digest together.
Missing or contradictory evidence blocks adoption; the previous lock value alone
is insufficient. Record this as builder-verified selection while leaving the
manifest's absent feature field explicitly unverified. Never pin a mutable
branch asset or an archive built locally.

## 2. Update the reviewed lock

Edit `app/src/main/marmotkit/MARMOT_VERSION` as one atomic pin:

- `mdk-sha` and matching `mdk-short-sha`
- `artifact-id`, `artifact-tag`, immutable `artifact-url`, and calculated
  `artifact-sha256`
- `archive-root`, manifest/workspace versions, Android API, and features
- the three API signature counts

Keep the old API counts initially. Prepare the new archive with an explicit
override:

```bash
./gradlew :app:stageMarmotKitApiSignature \
  -Pwhitenoise.marmotkit.artifactFile=/tmp/marmotkit-android.zip
```

If the public surface changed, preparation fails closed and reports the actual
type, UniFFI checksum, and helper-declaration counts. Review why they changed,
update the three counts deliberately, and rerun the command. Do not change a
count merely to make preparation pass.

Review `app/build/reports/marmotkit/marmotkit-api-signature.txt`. It records the
three generated Kotlin hashes, public proxy/record/error types, helper APIs, and
UniFFI API checksums. Compare it with the signature artifact from the previous
Android CI run so additions, removals, and signature changes are explicit.
Check the meaning of fields Android reads against the previous pin, too.
A field can stop carrying a result even when its signature stays the same.

## 3. Validate the consumer

Run `just precommit` and affected local tests under the
[CI request policy](ci-request-policy.md#local-precommit-gate).
MarmotKit pin changes get full hosted CI, including
`:app:stageMarmotKitApiSignature`, Kotlin compilation and the artifact-preparation
contracts. Local archive hashing, manifest and ELF inspection, and static
generated-source comparison remain required before changing the pin.

In the pull request, confirm these CI paths complete:

- Android compile, unit, lint, and release builds
- x86_64 packaged-MarmotKit instrumented smoke test
- production/staging release-runtime verification
- arm64 reproducibility verification
- PR preview and staging APK packaging where applicable

The refresh is complete only when the lock, generated API signature, consumer
compilation, and native/runtime checks agree on the same immutable artifact.

## Offline and cache behavior

After one successful preparation, Gradle `--offline` reuses the verified
content-addressed cache. For an air-gapped first preparation, use the explicit
artifact override above or set `WHITENOISE_MARMOTKIT_ARTIFACT_FILE`. Overrides
receive the same checksum, manifest, layout, ELF, API, and extracted-cache
validation as downloaded archives.
