# Physical attachment receive qualification

Refs [#1499](https://github.com/marmot-protocol/whitenoise-android/issues/1499).
The [controlled fixture](../../tools/attachment-fixture/README.md) supplies
generated ciphertext, disposable identities and an independent HTTP ledger.
The [prior emulator campaign](https://github.com/marmot-protocol/whitenoise-android/actions/runs/47502282310)
covered receipt, background receipt and resume.

## Limits at the reviewed Android base

Android `29242481114e71f680de75646fbc3a8af5a356c9` pins MarmotKit
`0.23.0-rc.1` (MDK `fa4920b2e62d11bc9a0f214602d224510b6d8dd3`).
The [native policy default](https://github.com/marmot-protocol/mdk/blob/fa4920b2e62d11bc9a0f214602d224510b6d8dd3/crates/marmot-app/src/config.rs)
allows 64 MiB of ciphertext per automatic transfer, subject to the account
policy and free disk. The [native explicit file transfer](https://github.com/marmot-protocol/mdk/blob/fa4920b2e62d11bc9a0f214602d224510b6d8dd3/crates/marmot-app/src/media/file_transfer.rs)
allows 900 MiB of ciphertext. The Android document picker and the fixture
upload endpoint each cap the single attachment at 512 MiB of ciphertext,
which is 512 MiB minus 16 bytes of plaintext. A transfer that hits an upload
cap provides no evidence about the receiving cap. A reduced-limit receive
run must name the setting it exercised. Negotiated group policy remains
tracked in [MDK #1355](https://github.com/marmot-protocol/mdk/issues/1355).

## Acceptance and evidence

| Case | Controlled fixture | Manual Android UI |
| --- | --- | --- |
| Cold small control and representative large Save | Separate successful acquisition and saved-file integrity. Correlate request IDs to verify zero acquisitions after Ready. | Measure Java and native baseline and peaks from before download through Save. Record size, peak phase, saved byte count and SHA-256. |
| Below and above limit | Use one valid encrypted file on each side of the applicable limit. Record the effective limit, refusal, memory and cleanup. | Check the supported Save, the size outcome, absence of a partial output and absence of repeated acquisition. |
| Held download, Cancel and Retry | `controller-cancel` proves native acknowledgement, socket close, ten terminal joins, a 30-second interval without another request, and the exact plaintext after one Retry. Its ledger distinguishes a full restart from a range continuation. | Tap Cancel and Retry once, then Save. Verify recipient bytes and check for temporary files after completion. |

Fixture native-source readback and platform Save each require their own
evidence. Keep blocked or failed runs with their qualified fields, the exact
APK pair and pin, model/API, and link conditions. Preserve raw ledgers and
device data privately.
