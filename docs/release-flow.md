# Release flow and MarmotKit channels

White Noise Android uses the same cross-platform release model as `whitenoise-ios`
and `whitenoise-mac`: two branches (`develop`, `master`), a strict RC-vs-Stable
channel boundary, and one immutable public release tag (`vYYYY.MM.DD`).

| Branch | MarmotKit channel | Builds | Purpose |
| --- | --- | --- | --- |
| `develop` (default) | Daily RC (`X.Y.Z-rc.N`) | `White Noise Staging` (`dev.ipf.whitenoise.android.staging`) | Continuous dogfooding & fast feedback; never bump versions or changelogs here |
| `master` | Stable only (`X.Y.Z`, CI enforced) | `White Noise` Production (`dev.ipf.whitenoise.android`) | Frozen 2–4 day internal soak (Play Internal + sideload APK) → zero-rebuild public release |

For signing keys, artifact verification, Play Console specifics, and Zapstore
publication recovery, see [android-release-pipeline.md](android-release-pipeline.md).

## 1. Everyday development on `develop`

- Branch features and fixes from `origin/develop` and open PRs targeting `develop`.
- Ordinary PRs run [compilation and static Android CI checks](ci-request-policy.md#queue-gated-pr-feedback-and-full-integration).
  After merge, full Android CI verifies the latest pushed `develop` commit.
  The twice-daily staging APK is built by a separate workflow.
- The daily `marmotkit-rc-bump.yml` workflow can open a draft PR for a newer MDK
  Release Candidate. For a manual update, use `just sync-rc` to preview the change
  and follow the [RC sync instructions](updating-marmotkit.md#manual-rc-sync-for-develop)
  to apply it and validate the resulting pin.
- A scheduled build on `develop` (03:07 and 15:07 UTC, plus manual dispatch on `develop` when needed) builds
  a signed `White Noise Staging` APK (`.github/workflows/android-staging-apk.yml`)
  with `-staging-<shortsha>` appended after full Android CI passes on that exact
  commit. A scheduled run waits for the head's CI while it is running. If that CI is red
  or cancelled, the run builds the newest of the head's 50 first-parent ancestors with
  green full Android CI; the APK name, version and tag then use that commit. Manual
  dispatch builds only the exact head: when its CI is still running, rerun staging after it passes.
- Every successful `develop` staging build is tagged on GitHub, matching the iOS and Mac
  staging nightlies: a lightweight `staging/YYYY.MM.DD` tag (UTC), or
  `staging/YYYY.MM.DD-<run_number>` when that day's tag already exists, with
  `-<run_attempt>` added when a rerun finds that name taken too. A commit that
  already has a `staging/*` tag is not tagged again, but the schedule still builds it
  because the APK artifact expires. Manual dispatch on `develop` tags by default
  (untick `tag_staging` to skip). The signed build runs only on `develop`, because the
  `android-staging-signing` environment that holds the staging signer admits no other ref.
- **Do not bump `versionName`, `versionCode`, or release changelogs on `develop`.**
  Staging installs side-by-side with Production in its own package and data container.

## 2. Cut a release candidate (`develop` → `master`)

When Staging looks healthy and full Android CI has passed on the exact
`develop` commit selected for release:

1. **Promote that build's MDK RC to Stable** in `marmot-protocol/mdk` (`just promote-rc <rc>`).
   MDK builds Stable from the exact verified RC source commit (zero Rust/JNI code diff).
2. **Branch `release/YYYY.MM.DD`** from the soaked `develop` commit (or its `staging/*` tag):
   ```bash
   git fetch origin develop master --tags
   git switch -c release/YYYY.MM.DD <soaked-develop-commit-or-staging-tag>
   ```
3. **Swap to Stable MarmotKit and record promotion evidence:**
   ```bash
   just promote-stable --create-staging-tag   # preview diff first
   just promote-stable --create-staging-tag --apply
   ```
   The scheduled staging build normally tags the soaked commit already; `--create-staging-tag` is only
   needed for an untagged commit. Push the `staging/*` bookmark tag if one was created
   (`git push origin staging/...`).
4. **Bump version, changelog, and Settings baselines once:**
   - Advance `versionName` (`YYYY.MM.DD`) and `versionCode` (`+1`) in `app/build.gradle.kts`.
   - Add `fastlane/metadata/android/en-US/changelogs/<code>.txt` and update `release_notes`
     in `zapstore.yaml`.
   - Update deterministic Settings version fixtures / Roborazzi baselines and run
     `just verify-release-metadata`.
5. **Open a PR into `master` (`--base master`)** and merge via a **regular merge commit**
   (preserving linear first-parent history on `master` and clean git ancestry with `develop`).

## 3. Multi-day internal soak on `master`

- Merging to `master` automatically starts:
  - **Android Production Build** (`.github/workflows/android-production-release.yml`): waits up to
    one hour for green full Android CI on the exact `master` release commit, then
    requests `android-release-signing` approval. It rechecks the CI evidence after
    approval, builds and verifies the ARM64 direct APK +
    4-ABI Play AAB + R8 mappings + `release-manifest.json` (retained 30 days), and then queues
    **Play Internal** behind 1-click `google-play-internal` approval. **Play Internal** enforces
    a passing **Android Reproducible Release Verify** (`push` or `workflow_dispatch`) run for
    that exact `master` commit before uploading; approving `google-play-internal` early fails
    the verification step without uploading until reproducibility passes and the failed job is
    re-run (or retried via **Android Release - GitHub Draft or Play Internal**).
  - **Android Reproducible Release Verify** (`.github/workflows/android-repro-verify.yml`) on
    that exact commit.
- Soak this frozen Production build internally (Play Internal and/or sideloaded signed APK from
  the CI bundle) for 2–4 days while `develop` keeps moving unblocked.
- **If the soak finds a bug:** land a targeted fix PR on `master` that bumps `versionCode` by
  `+1` (Play never allows reusing a `versionCode`), keep the Stable MarmotKit pin (or adopt a
  Stable patch release), and let the new `master` push build and upload the replacement candidate.

## 4. Public release (zero rebuild)

Once internal soak, full Android CI and **Android Reproducible Release Verify**
pass on that exact `master` commit:

1. **Tag the qualified `master` commit** (pinning the soaked build run ID and manifest SHA-256 in the tag annotation so promotion never drifts to a later unsoaked build):
   ```bash
   git fetch origin master --tags
   git checkout origin/master
   just tag-release --build-run-id <run-id> --manifest-sha256 <manifest-sha256>
   git push origin vYYYY.MM.DD
   ```
   Never move or delete an existing tag. Once `vYYYY.MM.DD` has shipped publicly,
   any replacement release uses a fresh calendar `versionName` and higher `versionCode`.
2. **GitHub Release (automatic on `v*` tag push):** `.github/workflows/android-github-release.yml`
   verifies `origin/master` ancestry, verifies **Android Reproducible Release Verify** passed for
   the tagged commit, reuses the exact verified `Android Production Build` bundle (no rebuild),
   and publishes the GitHub Release.
3. **Google Play Production:** promote the already-soaked Play Internal release to Production
   in Google Play Console.
4. **Zapstore (deliberate manual dispatch):** run **Android Zapstore - PUBLIC Publication** on
   `master` with `expected_version` and `confirmation="PUBLISH ZAPSTORE <version>"` (omitting
   `build_run_id`/`manifest_sha256` auto-resolves the unique verified bundle for the tag/master)
   and approve `zapstore-production`. Fresh submissions stop in `prepare` if qualifying
   **Android Reproducible Release Verify** evidence is missing, while verification-only readback
   for already-public or retained-intent submissions remains available.

## 5. Sync `master` back into `develop`

After shipping, open a quick PR merging `master` back into `develop` (`--base develop`):
- Keep `develop`'s RC `app/src/main/marmotkit/MARMOT_VERSION` pin (do not downgrade `develop` to
  an older Stable pin) and remove `app/src/main/marmotkit/STABLE_PROMOTION.json` when `develop`
  is on an RC.
- Keep the bumped `versionName`/`versionCode`, new `changelogs/<code>.txt`, `zapstore.yaml`,
  Settings screenshot baselines, and any soak hotfixes from `master`.

## Repository protection rules

- `develop` is the default branch (PRs + Android CI required; no force-push or delete).
- `master` requires PRs, current-base CI, signed commits, and uses `MERGE` commits in the merge
  queue so `develop` ↔ `master` ancestry stays intact.
- Tag rulesets protect `staging/*`, `v*`, and `android-v*` from deletion or force-update, and
  restrict `v*` tag creation to release maintainers/admins.
