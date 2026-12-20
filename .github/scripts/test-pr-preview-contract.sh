#!/usr/bin/env bash
set -euo pipefail

workflow=.github/workflows/android-pr-preview-publish.yml
build=.github/workflows/android-pr-apk.yml
cleanup=.github/workflows/android-pr-preview-cleanup.yml
gradle=app/build.gradle.kts
publisher=.github/scripts/publish-pr-apk-to-github-release.sh

reject() {
  local pattern=$1 file=$2
  if grep -Fq -- "$pattern" "$file"; then
    printf 'Forbidden preview-workflow pattern found in %s: %s\n' "$file" "$pattern" >&2
    exit 1
  fi
}

# Guard the security and update-in-place contracts against accidental edits.
# Require the block form and inspect every event entry, even after comments.
publisher_triggers=$(sed -n '/^on:$/,/^[^[:space:]#]/{ /^  [^[:space:]#]/p; }' "$workflow")
if [[ "$publisher_triggers" != '  workflow_run:' ]]; then
  printf 'Expected workflow_run as the only publisher event\n' >&2
  exit 1
fi
grep -Fq "head_repository.full_name == github.repository" "$workflow"
grep -Fq 'PR_PREVIEW_KEYSTORE_BASE64: ${{ secrets.PR_PREVIEW_KEYSTORE_BASE64 }}' "$workflow"
reject 'PR_PREVIEW_KEYSTORE' "$build"
publisher_jobs=$(sed -n '/^jobs:[[:space:]]*\(#.*\)\?$/,$p' "$workflow" | sed -nE 's/^  ([A-Za-z0-9_-]+):([[:space:]]*(#.*)?)?$/\1/p')
if [[ "$publisher_jobs" != $'prepare\npublish' ]]; then
  printf 'Expected android-pr-preview-publish.yml to define only prepare and publish jobs, got: %s\n' "$publisher_jobs" >&2
  exit 1
fi
prepare_job=$(awk '/^  prepare:([[:space:]]*(#.*)?)?$/{in_p=1;next} /^  [^[:space:]#]/{in_p=0} in_p{print}' "$workflow")
publish_header=$(awk '/^  publish:([[:space:]]*(#.*)?)?$/{in_p=1;next} in_p && (/^    steps:([[:space:]]*(#.*)?)?$/ || /^  [^[:space:]#]/){exit} in_p{print}' "$workflow")
[[ -n "$prepare_job" && -n "$publish_header" ]]
grep -Eq '^    environment:[[:space:]]*android-preview-signing([[:space:]]*(#.*)?)?$' <<< "$publish_header"
if grep -Eq '^    environment:' <<< "$prepare_job" || grep -Fq 'PR_PREVIEW_' <<< "$prepare_job"; then
  printf 'Prepare job must not enter a signing environment or read preview signing secrets\n' >&2
  exit 1
fi
for other_workflow in .github/workflows/*.yml .github/workflows/*.yaml; do
  [[ -e "$other_workflow" && "$other_workflow" != "$workflow" ]] || continue
  for token in android-preview-signing PR_PREVIEW_KEYSTORE PR_PREVIEW_KEY_ALIAS PR_PREVIEW_KEY_PASSWORD PR_PREVIEW_CERT_SHA256; do
    reject "$token" "$other_workflow"
  done
done
grep -Fq 'create("preview")' "$gradle"
grep -Fq 'applicationIdSuffix = ".preview"' "$gradle"
grep -Fq 'applicationIdSuffix = ".preview.pr$previewIdentity"' "$gradle"
grep -Fq 'val prPreviewVersionCode = 2_000_000_000' "$gradle"
grep -Fq 'manifestPlaceholders["appName"] = "White Noise PR"' "$gradle"
grep -Fq 'manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_preview"' "$gradle"
grep -Fq 'assemblePreviewPlayRelease' "$build"
grep -Fq 'Configure transport-safe preview packaging' "$build"
grep -Fq 'packaging.jniLibs.useLegacyPackaging = true' "$build"
grep -Fq -- '-I "$PR_PREVIEW_INIT_SCRIPT"' "$build"
# The ABI injection alone makes AGP stamp android:testOnly="true", which would
# limit preview APKs to ADB installs. Keep the explicit override.
grep -Fq -- '-Pandroid.injected.testOnly=false' "$build"
reject '-Pandroid.injected.testOnly=true' "$build"
grep -Fq 'include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")' "$gradle"
grep -Fq 'create("play")' "$gradle"
grep -Fq 'buildConfigField("boolean", "SELF_UPDATE_ENABLED", "false")' "$gradle"
grep -Fq 'Verify current PR head' "$workflow"
grep -Fq 'Recheck PR head before description update' "$workflow"
grep -Fq 'Recheck PR head before upload' "$workflow"
grep -Fq 'Test trusted publisher contract' "$workflow"
grep -Fq '.github/scripts/test-pr-preview-validation.sh' "$workflow"
grep -Fq 'pulls/${stable_pr}' "$workflow"
grep -Fq 'workflow_run.head_repository.full_name' "$workflow"
grep -Fq 'workflow_dispatch:' "$build"
# Preview builds require an explicit candidate request, never every PR push.
reject '  pull_request:' "$build"
reject '  push:' "$build"
grep -Fq 'Resolve exact current internal PR head' "$build"
grep -Fq "(github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/master') ||" "$build"
grep -Fq 'github.event.pull_request.head.repo.full_name == github.repository' "$build"
# The PR, head and channels come from the builder's request job, which runs no
# PR code, and never from provenance files written next to PR code.
grep -Fq 'Bind candidates to the trusted request and current PR' "$workflow"
grep -Fq 'checks: read' "$workflow"
grep -Fq 'sparse-checkout: .github/scripts' "$workflow"
grep -Fq 'python3 -I "$verifier" select-job "$RUNNER_TEMP/builder-jobs.jsonl" "$BUILD_RUN_ATTEMPT"' "$workflow"
grep -Fq 'python3 -I "$verifier" verify "$RUNNER_TEMP/request-annotations.jsonl"' "$workflow"
# No record, no signature: there is no fallback to candidate provenance.
reject 'master-builder.yml' "$workflow"
reject '|| status=$?' "$workflow"
grep -Fq 'python3 -I .github/scripts/verify-pr-preview-request.py candidates "$BUILD_RUN_NUMBER" candidates' "$workflow"
reject 'provenance_value' "$workflow"
grep -Fq '    name: Resolve preview request' "$build"
grep -Fq "printf '::%s title=%s::%s\\n' notice pr-preview-request \"\$record\"" "$build"
grep -Fq '    needs: request' "$build"
reject '::notice title=pr-preview-request' "$build"
python3 .github/scripts/test-verify-pr-preview-request.py
# The verifier finds each candidate by its build job's matrix name and upload name.
grep -Fq '    name: Build untrusted preview candidates' "$build"
grep -Fq '          name: pr-preview-${{ matrix.channel }}' "$build"
grep -Fq 'BUILD_JOB = "Build untrusted preview candidates ({})"' .github/scripts/verify-pr-preview-request.py
grep -Fq 'ARTIFACT = "pr-preview-{}"' .github/scripts/verify-pr-preview-request.py
reject 'branches: [master]' "$build"
grep -Fq 'Update PR description with preview links' "$workflow"
grep -Fq '.github/scripts/update-pr-preview-links.js' "$workflow"
grep -Fq 'stable app identity; keeps app data when switching PRs' .github/scripts/update-pr-preview-links.js
# Both trusted jobs must use the publisher run's SHA, even if develop moves.
[[ $(grep -Fxc '          ref: ${{ github.sha }}' "$workflow") -eq 2 ]]
reject 'ref: ${{ github.event.repository.default_branch' "$workflow"
reject 'github.event.workflow_run.repository.default_branch' "$workflow"
# Only the master builder's manual dispatch reaches the preview signing key; a
# modified builder on another branch runs that branch's copy and must be refused.
grep -Fq "github.event.workflow_run.event == 'workflow_dispatch' &&" "$workflow"
grep -Fq "github.event.workflow_run.head_branch == 'master' &&" "$workflow"
grep -Fq "github.event.workflow_run.path == '.github/workflows/android-pr-apk.yml' &&" "$workflow"
reject "github.event.workflow_run.event == 'pull_request'" "$workflow"
grep -Fq '[[ "$BUILDER_BRANCH" == master && "$BUILDER_PATH" == .github/workflows/android-pr-apk.yml ]]' "$workflow"
grep -Fq '/git/ref/heads/master' "$workflow"
grep -Fq 'compare/${BUILDER_SHA}...${master_sha}' "$workflow"
# The description step used by manual backfills keeps the validated candidate HEAD_SHA.
if grep -Eq '^[[:space:]]+HEAD_SHA: \$\{\{ github\.event\.workflow_run\.head_sha \}\}$' "$workflow"; then
  printf 'Description step must use the validated candidate HEAD_SHA.\n' >&2
  exit 1
fi
grep -Fq 'headSha.slice(0, 12)' .github/scripts/update-pr-preview-links.js
grep -Fq 'ref: ${{ needs.request.outputs.head_sha }}' "$build"
grep -Fq 'restore missing preview links' "$build"
grep -Fq -- '--min-sdk-version 34' .github/scripts/sign-pr-preview-candidates.sh
grep -Fq 'cancel-in-progress: false' "$workflow"
grep -Fq 'needs: prepare' "$workflow"
grep -Fq 'group: android-pr-preview-publish-pr-${{ needs.prepare.outputs.pr_number }}' "$workflow"
reject 'group: android-pr-preview-publish-${{ github.event.workflow_run.head_repository.full_name }}' "$workflow"
grep -Fq 'bound=$(printf '"'"'pr_number=%s\nhead_sha=%s\nchannels=%s'"'"' "$PR_NUMBER" "$HEAD_SHA" "$CHANNELS")' "$workflow"
grep -Fq 'Verify signed previews' "$workflow"
grep -Fq '.github/scripts/stage-signed-pr-preview-candidates.sh signed candidates signed-check' "$workflow"
grep -Fq 'PR_PREVIEW_CERT_SHA256: ${{ secrets.PR_PREVIEW_CERT_SHA256 }}' "$workflow"
reject 'pull_request_target:' "$build"
grep -Fq 'contents: write' "$workflow"
grep -Fq 'GH_TOKEN: ${{ github.token }}' "$workflow"
grep -Fq 'PREVIEW_CHANNEL="$channel"' "$workflow"
grep -Fq '.github/scripts/publish-pr-apk-to-github-release.sh' "$workflow"
reject 'BLOSSOM_UPLOAD_NSEC' "$workflow"
# Cleanup and publication must share a queue. The cleanup job runs only
# trusted code on close, with release write access and PR read access.
grep -Fq 'pull_request_target:' "$cleanup"
grep -Fq 'types: [closed]' "$cleanup"
grep -Fq 'ref: ${{ github.event.repository.default_branch }}' "$cleanup"
grep -Fq 'persist-credentials: false' "$cleanup"
grep -Fq 'group: android-pr-preview-publish-pr-${{ github.event.number }}' "$cleanup"
grep -Fq 'queue: max' "$cleanup"
grep -Fq 'queue: max' "$workflow"
grep -Fq 'contents: write' "$cleanup"
grep -Fq 'pull-requests: read' "$cleanup"
reject 'pull-requests: write' "$cleanup"
reject 'secrets.' "$cleanup"
reject 'github.event.pull_request.head.sha' "$cleanup"
grep -Fq '.github/scripts/pr-preview-release-assets.sh prune' "$cleanup"
grep -Fq '.github/scripts/pr-preview-release-assets.sh check-capacity "${channels[@]}"' "$workflow"
bash .github/scripts/test-pr-preview-release-assets.sh

# Candidates are downloaded by the immutable artifact IDs that prepare selected
# for the triggering attempt, never by name: a rerun can leave several
# same-named artifacts in one run.
reject 'gh run download' "$workflow"
# A retried publisher for a superseded builder attempt refuses in prepare and
# again just before upload, so the newest attempt's APK stays published.
[[ $(grep -Fc '[[ "$latest_attempt" == "$BUILD_RUN_ATTEMPT" ]] || {' "$workflow") -eq 2 ]]
[[ $(grep -Fc 'BUILD_RUN_ATTEMPT: ${{ github.event.workflow_run.run_attempt }}' "$workflow") -eq 2 ]]
grep -Fq 'python3 -I "$verifier" select-artifacts "$RUNNER_TEMP/builder-jobs.jsonl"' "$workflow"
grep -Fq '"$RUNNER_TEMP/builder-artifacts.jsonl" "$BUILD_RUN_ID" "$BUILD_RUN_ATTEMPT"' "$workflow"
grep -Fq 'trusted/.github/scripts/download-pr-preview-candidates.sh "$artifacts" candidates' "$workflow"
grep -Fq 'run: .github/scripts/download-pr-preview-candidates.sh "$ARTIFACTS" candidates' "$workflow"
grep -Fq 'ARTIFACTS: ${{ needs.prepare.outputs.artifacts }}' "$workflow"
grep -Fq 'actions/artifacts/${artifact%%:*}/zip' .github/scripts/download-pr-preview-candidates.sh
grep -Fq 'python3 -I "$verifier" extract' .github/scripts/download-pr-preview-candidates.sh
for selection in '' 'isolated=1:sha256:'"$(printf '0%.0s' {1..64})" 'stable=1:sha256:abc' \
  'stable=1:sha256:'"$(printf '0%.0s' {1..64})"',debug=2:sha256:'"$(printf '0%.0s' {1..64})"; do
  if GITHUB_REPOSITORY=example/example .github/scripts/download-pr-preview-candidates.sh "$selection" "$(mktemp -d)/c" 2>/dev/null; then
    printf 'Candidate download accepted a malformed selection: %s\n' "$selection" >&2
    exit 1
  fi
done
# Stable remains the default; an explicitly requested isolated candidate is also signed and published.
grep -Fq 'channel: ${{ fromJSON(needs.request.outputs.channels) }}' "$build"
grep -Fq "INCLUDE_ISOLATED: \${{ inputs.include_isolated && 'true' || 'false' }}" "$build"
grep -Fq 'include_isolated:' "$build"

# The public link must be a stable, per-PR APK asset and publication must fail
# closed if the final browser response regresses to an inline ZIP.
grep -Fq 'asset_name="whitenoise-pr-${PR_NUMBER}-${PREVIEW_CHANNEL}.apk"' "$publisher"
grep -Fq 'gh release upload "$release_tag" "$staged_apk"' "$publisher"
grep -Fq 'application/vnd.android.package-archive' "$publisher"
grep -Fq 'content-disposition' "$publisher"
grep -Fq 'filename=${asset_name,,}' "$publisher"
reject 'application/zip' "$publisher"

# ABI-targeted unsigned builds use intermediates; reject missing or ambiguous APKs.
selector=$(sed -n '/^          shopt -s nullglob$/,/^          apk=${apks\[0\]}$/p' "$build")
test -n "$selector"
# Repeat the cardinality assertion as the final command. Bash suppresses
# errexit for `[[ ... ]]` in some caller contexts, while the final status is
# stable whether this fixture is executed directly or from an `if` condition.
selector_test="$selector"$'\n''[[ ${#apks[@]} -eq 1 ]]'
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
for location in outputs intermediates; do
  directory="$fixture/app/build/$location/apk/previewPlay/release"
  mkdir -p "$directory"
  touch "$directory/app-arm64-v8a-release.apk"
  (cd "$fixture" && bash -ec "$selector_test")
  rm "$directory/app-arm64-v8a-release.apk"
done
if (cd "$fixture" && bash -ec "$selector_test"); then
  echo 'Missing APK unexpectedly accepted' >&2
  exit 1
fi
touch "$fixture"/app/build/{outputs,intermediates}/apk/previewPlay/release/app-arm64-v8a-release.apk
if (cd "$fixture" && bash -ec "$selector_test"); then
  echo 'Ambiguous APKs unexpectedly accepted' >&2
  exit 1
fi

# The copied staging identity names only one exact merged PR, and a lookup failure never blocks a build.
staging=.github/workflows/android-staging-apk.yml
source_pr_step=$(sed -n '/^          source_pr=""$/,/^          echo "APP_SOURCE_PR=/p' "$staging")
test -n "$source_pr_step"
grep -Fq 'pull-requests: read' "$staging"
# A scheduled run may build an ancestor of its develop head: the step must name the built commit.
export GITHUB_REPOSITORY=example/app STAGING_SOURCE_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
export GITHUB_SHA=cccccccccccccccccccccccccccccccccccccccc
export GITHUB_ENV="$fixture/source-pr.env"
# Stands in for the source PR lookup and fails on any request other than the built commit.
gh() {
  [[ $* == "api repos/example/app/commits/$STAGING_SOURCE_SHA/pulls" ]] || { echo "unexpected gh $*" >&2; exit 1; }
  if [[ $LOOKUP_STATUS != 0 ]]; then return "$LOOKUP_STATUS"; fi
  printf '%s' "$LOOKUP_PULLS"
}
export -f gh
check_source_pr() {
  local expected=$1
  export LOOKUP_PULLS=$2 LOOKUP_STATUS=${3:-0}
  bash -euo pipefail -c "$source_pr_step"
  [[ $(cat "$GITHUB_ENV") == "APP_SOURCE_PR=$expected" ]]
  : > "$GITHUB_ENV"
}
check_source_pr 42 '[{"number":42,"merged_at":"2026-11-12","merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]'
check_source_pr '' '[]'
check_source_pr '' '[{"number":42,"merged_at":null,"merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]'
check_source_pr '' '[{"number":42,"merged_at":"2026-11-12","merge_commit_sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}]'
check_source_pr '' '[{"number":42,"merged_at":"2026-11-12","merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"number":43,"merged_at":"2026-11-12","merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]'
check_source_pr '' '[]' 1
check_source_pr '' 'invalid JSON'
check_source_pr '' '[{"number":44,"merged_at":"2026-11-12","merge_commit_sha":"cccccccccccccccccccccccccccccccccccccccc"}]'
unset STAGING_SOURCE_SHA

# Run the actual resolver with fake PR reads. Refused requests must export no source.
resolver=$(awk '
  /^      - name: Resolve exact current internal PR head$/ { step=1; next }
  step && /^      - name:/ { exit }
  step && /^        run: \|$/ { script=1; next }
  script && /^          / { print substr($0, 11) }
' "$build")
[[ $resolver == 'set -euo pipefail'* ]]
export EVENT_NAME=workflow_dispatch REQUESTED_PR_NUMBER=42
export GITHUB_REPOSITORY=marmot-protocol/whitenoise-android
export GITHUB_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
export PR_HEAD=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
export GITHUB_OUTPUT="$fixture/resolver.output" GITHUB_ENV="$fixture/resolver.env"
gh() {
  [[ $* == "api repos/$GITHUB_REPOSITORY/pulls/$REQUESTED_PR_NUMBER --jq "* ]] || return 1
  printf 'open\t%s\t%s\n' "$PR_HEAD" "$GITHUB_REPOSITORY"
}
export -f gh

check_resolver() {
  local label=$1 expected=$2
  rm -f -- "$GITHUB_OUTPUT" "$GITHUB_ENV"
  if EXPECTED_HEAD=$3 EXPECTED_WORKFLOW_SHA=$4 bash -c "$resolver"; then
    [[ $expected == accept ]] || { printf 'Resolver accepted %s\n' "$label" >&2; return 1; }
    [[ $(cat "$GITHUB_OUTPUT") == "$(printf 'pr_number=42\nhead_sha=%s' "$PR_HEAD")" ]]
  else
    [[ $expected == refuse ]] || { printf 'Resolver refused %s\n' "$label" >&2; return 1; }
    [[ ! -e $GITHUB_OUTPUT && ! -e $GITHUB_ENV ]]
  fi
}

check_resolver 'matching pins' accept "$PR_HEAD" "$GITHUB_SHA"
check_resolver 'legacy dispatch' accept '' ''
check_resolver 'moved PR head' refuse "$GITHUB_SHA" "$GITHUB_SHA"
check_resolver 'moved workflow' refuse "$PR_HEAD" "$PR_HEAD"
check_resolver 'head only' refuse "$PR_HEAD" ''
check_resolver 'workflow only' refuse '' "$GITHUB_SHA"
