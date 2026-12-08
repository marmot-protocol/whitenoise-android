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

## Current acceptance

| Case | Recipient Save and source evidence still required |
| --- | --- |
| Normal send | Small and file-backed PDFs with each choice. Check exact original hashes for Keep metadata, historical markers and preserved capabilities for removal, and unchanged source hashes for both. |
| Restored draft | Set each choice before stopping the isolated sender. Reopen the chat and send without repicking. Current policy restores original draft bytes and defaults to removal. Keep metadata persistence is open. |
| Recoverable upload failure | Fail before publication, tap Retry without repicking, and observe exactly one publication. Verify each choice against the recipient's saved bytes. |
| Mixed send | Give each PDF a different choice and verify the saved bytes independently, including a historical revision. |
| Signed and protected PDFs | Verify Cancel publishes nothing. Explicit Send as is must preserve entire originals. Use a verifiably signed file when checking that the signature remains valid. |

The removal check compares page count and render, searchable text, tags, outline,
links, form values, annotations and attachments where present. Embedded JPEG
metadata and PDF/A identification have separate assertions. Office and other
generic formats await a product scope decision before any preparation coverage
can be claimed.
