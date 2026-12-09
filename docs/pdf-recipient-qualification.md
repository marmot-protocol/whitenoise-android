# PDF recipient qualification

Refs [#3377](https://github.com/marmot-protocol/whitenoise-android/issues/3377).
The [PDF policy](pdf-metadata-policy.md) defines the removed properties and the
capabilities a rewriter must preserve. The permanent manual cases are
[MED-064](manual-release-testing/cases/MED-064.md) and
[MED-065](manual-release-testing/cases/MED-065.md).

## Prior recipient Save evidence

The [#4806 candidate build](https://github.com/marmot-protocol/whitenoise-android/actions/runs/47573246447)
used Android source `2d83935ee8d38e52b30f9118c23e264c309d6a93`, MarmotKit
`0.21.0-rc.2` (MDK `4fca0df00654826734fdfb8bcce3fa8af8725f41`) and signed APK
SHA-256 `e66b3a94e4ae41b3d2436737907437de465ec15276d30d87e4f7acfb8e60fc2b`.
The send ran on a Pixel 9 Pro XL and the disposable recipient saved on an
Android 16 emulator. The retained source and recipient copies were rechecked.

| Small PDF, normal send | Source SHA-256 | Recipient SHA-256 | Observed result |
| --- | --- | --- | --- |
| Remove metadata | `6ad7f6fc01f40780cc95d9f4f6ca1714b1f8149bce2c194f3a3adc2d6b6f8ff6` | `36ed17d361e8eafa84fca07131d1ac0ff2e717712a97e5800f9dd12263b3bed6` | Synthetic Info/XMP markers cleared. Both 3,849-byte files render two identical pages. |
| Explicit Send as is | `74ce0bae9ed01f64621bafa0926942c0014083022e1cf8b11cbb388563440a66` | Same as source | The original 4,112 bytes reached Save. The fixture carries a synthetic signature marker. |

[#4787](https://github.com/marmot-protocol/whitenoise-android/pull/4787) covers
rendering and generated inputs at the preparation boundary, including both
metadata choices and file-backed staging. The Android mixed batch checks each
payload's raw markers and rendered pages. `DocumentUploadPrivacyCoverageTest`
inflates the historical object streams and checks the private values there.
The two checks inspect preparation output.

## Follow-up on Android 16

The exact signed #4806 APK was also exercised with two disposable accounts in a
new conversation. The normal send of the 4,038-byte incremental fixture reached
the recipient. The recipient saw **Not enough storage** on download at about
341 MiB free, so the run produced no new saved copy.

The sender then staged a 34,607,216-byte incremental PDF through Files and
selected **Keep metadata**. The card displayed **Sends with metadata**. After
force-stopping the isolated package and reopening the same conversation, the
file was absent from the shelf. This run failed at draft restoration, before
the selected policy could be checked or the file sent. Both source file
hashes matched before and after the session.

## Pixel 9a recipient Save

The [qualification APK](https://github.com/marmot-protocol/whitenoise-android/actions/runs/48176222391)
used Android source `41c67cb4b0688e72f42686311725168d90107464`, MarmotKit
`0.23.0-rc.1` (MDK `fa4920b2e62d11bc9a0f214602d224510b6d8dd3`) and installed
app SHA-256 `cc5c37f5256d817152f310456dda046b0c2596a930bf26ed3b6fd3fe53d413d5`.
The Pixel 9a ran API 37. An isolated Android 16 emulator with the same app
sent the Retry cases to the Pixel. The PR records the source and
recipient digests for each case.

| Case | Observed result |
| --- | --- |
| Normal Remove, 4,038 B and 34,607,216 B incremental PDFs | The recipient saved both. The private markers were gone from raw and decoded historical objects. The rendered pages, text, bookmarks and annotations matched their sources. |
| Normal Keep, 34,607,216 B incremental PDF | The recipient saved all bytes with the original SHA-256. |
| Mixed selection | Keep sent an exact copy of the chosen PDF. The other PDF kept its render, text and filled form value after removing author, title and embedded JPEG camera and GPS metadata. |
| Signed and protected originals | Cancel kept the batch staged without an outgoing message. Explicit **Send as is** gave exact recipient copies. The saved signed PDF's CMS signature verified, and the protected PDF stayed encrypted. |
| Small and file-backed Remove and Keep Retry | A temporary connection fault for the isolated emulator app produced **Upload failed** for each file. Each explicit Retry produced one matching recipient message without repicking. Remove yielded the verified cleaned bytes, and Keep matched the original SHA-256. |
| Small PDF restored with default removal | The sender picked the PDF before force-stop and sent it from the restored shelf. The recipient saved the verified cleaned payload. |

The small PDF set to **Keep metadata** before a force-stop did restore on the
Pixel. Its card changed from **Sends with metadata** to **Metadata removed on
send**. Sending as restored gave the recipient the same cleaned bytes as the
normal Remove case, SHA-256
`d0399f20feedf3366dc1f0a1de27cdf64f1e19c3e2284c7127c34fb1b0a84983`. The
source SHA-256 stayed
`995b2de37c9b35cb7fe6e602f28dbf0a8bae0144ea4cf89b6edc75a25ec467f3`.
This is a failed Keep persistence case with an actual recipient Save.

In an earlier Pixel file-backed default-removal run, the caption restored
after force-stop but the attachment was absent during the observation window.
The follow-up run restored a small PDF and the caption after both cards had
shown default removal before force-stop. The file-backed PDF stayed absent.
On the current APK in the emulator, the file-backed PDF set to Keep also
disappeared from the shelf after restart while its caption restored. No
file-backed draft reached recipient Save.

## Remaining acceptance

| Case | Recipient Save and source evidence still required |
| --- | --- |
| Restored file-backed PDF | Restore the file-backed selection with each choice, send without repicking and verify the corresponding saved payload. |
| Restored small PDF with Keep | Persist Keep for the exact native draft attachment and verify the recipient saves the original bytes. |

The removal acceptance check compares page count and render, searchable text,
tags, outline, links, form values, annotations and attachments where present.
Embedded JPEG metadata and PDF/A identification have separate assertions.
Office and other generic formats await a product scope decision before any
preparation coverage can be claimed.
