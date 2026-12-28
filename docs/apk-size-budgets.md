# APK size budgets

The signed staging and production **arm64-v8a direct APKs** have separate file-size
budgets in [`config/apk-size-budgets.json`](../config/apk-size-budgets.json). These
protect the bytes uploaded and distributed, including ZIP alignment and signing
overhead. They do not measure installed size, Play AABs/splits, other ABIs, preview
APKs or benchmark fixtures.

The budget checker rejects a missing, unreadable, symlinked or invalid APK. A file
exactly at its limit passes; a file one byte larger fails. A passing budget check
does not replace the existing signer, application identity, runtime, ABI,
packaging or release-bundle verification.

## Measured bases and allowance

| Build | Measured APK bytes | Growth allowance | Budget bytes | Budget |
| --- | ---: | ---: | ---: | ---: |
| Staging | 69,315,105 | 10% | 76,546,048 | 73 MiB |
| Production | 121,416,219 | 121% | 268,435,456 | 256 MiB |

Each limit is the baseline plus its allowance, rounded **up** to a whole MiB
(1,048,576 bytes). Staging keeps a 10% allowance, which permits modest dependency and
code growth while making a larger increase a review decision. Production uses a 121%
allowance to give a fixed 256 MiB ceiling, so ordinary growth does not block a
release. The budget check logs each APK's total size and remaining headroom, and the
component size report shows which parts of the APK take up the space. The production
ceiling matches the in-app updater, which refuses larger APKs (`MAX_APK_BYTES` in
`AppSelfUpdateDownloader.kt`), so the checker rejects any production limit above 256
MiB; the staging limit is not a measured platform or service maximum. The checker
validates the arithmetic in the configuration and accepts an allowance up to 200%.

The bases come from successful signed builds and their component reports:

- **Staging:** [run 49816207604, attempt 1](https://github.com/marmot-protocol/whitenoise-android/actions/runs/49816207604/attempts/1),
  December 16, 2026, source `68f6a9fc26cf701b45ea170f1fcf134efdd049f3`.
  [Component report artifact](https://github.com/marmot-protocol/whitenoise-android/actions/runs/49816207604/artifacts/17016411557),
  `staging.json` field `apk_bytes`. The budget configuration records the APK and
  MarmotKit `0.24.0-rc.2` archive digests.
- **Production:** [run 50780283128, attempt 1](https://github.com/marmot-protocol/whitenoise-android/actions/runs/50780283128/attempts/1),
  December 21, 2026, source `4592e561224c36fb64edfa797d43fc59323b39c1`.
  Report artifact `apk-size-production-4592e561224c36fb64edfa797d43fc59323b39c1-50780283128-1`,
  ID `17431861282`, `production.json` field `apk_bytes`.
  The signed production APK was built, verified and uploaded in
  [bundle artifact `17430789995`](https://github.com/marmot-protocol/whitenoise-android/actions/runs/50780283128/artifacts/17430789995).
  MarmotKit `0.24.0`; its archive digest is recorded in the budget configuration.
  This is build evidence only, not a claim of public distribution or a measurement of
  current `develop`. Check the next signed production candidate against the budget
  before qualifying it for distribution.

These APKs have different sources and native dependencies. Their sizes establish
independent baselines; comparing them does not demonstrate a size reduction.
Report bytes are the APK size, not the size of the Actions artifact ZIP.

## Where enforcement happens

- Staging's `verify-staging-apk-transport.sh` runs the budget check before checking
  its package and compressed native-library layout. The staging workflow requires
  this verification before uploading the signed APK or creating a staging tag.
  The measured 73 MiB budget governs this check. Marmot media publication has
  a separate transport limit that remains unmeasured.
- `prepare-production-release.sh` checks the unique signed arm64 APK before
  collecting the production bundle. The production workflow requires this script
  to succeed before uploading the bundle or handing it to distribution jobs.
  Existing immutable bundles are not re-budgeted during later promotion.

The component reports remain observational and help diagnose growth. They run
and are retained even after a budget rejection, using the original signed build
output. Their failure does not bypass the separate mandatory budget check.
Exceeding a budget fails preparation. Release entry points always load the
checked-in policy; there is no automatic budget increase.

## Inspect a candidate or propose a new baseline

From the repository root, inspect an already-built APK without installing it:

```bash
python3 .github/scripts/check-apk-size-budget.py /path/to/candidate.apk --flavor staging
python3 .github/scripts/apk-size-report.py /path/to/candidate.apk --flavor staging
```

Use `--flavor production` for the production arm64 APK. When a candidate exceeds
its budget, compare its component report with the baseline and investigate the
increase first. A justified budget update records the exact signed candidate,
source SHA, successful build run and attempt, measured byte count and native
artifact identity/digest in the configuration, with the component report as
review evidence. Keep the allowance explicit and recalculate the limit. Do not
label a new staging budget as a confirmed transport limit.

The SDK-free fixture checks are:

```bash
python3 .github/scripts/test-apk-size-budget.py
bash .github/scripts/test-staging-apk-transport.sh
python3 .github/scripts/test-apk-size-report.py
```

They run in Android CI's release-tooling step and before the signed staging
build. Signed release builds and the existing runtime checks remain CI evidence.
