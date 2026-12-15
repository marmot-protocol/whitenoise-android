#!/usr/bin/env bash
# Qualify only synthetic text against the released translator on a disposable CI AVD.
set -euo pipefail

scratch=$(mktemp -d "${RUNNER_TEMP:?}/offline-translator.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT

apk="$scratch/translator.apk"
publisher_url=https://github.com/DavidVentura/offline-translator/releases/download/v0.8.7/translator-arm64-0.8.7.apk
curl=(curl --disable --fail --silent --show-error --location --proto '=https' --proto-redir '=https'
      --retry 2 --connect-timeout 15 --max-time 120)
"${curl[@]}" "$publisher_url" --output "$apk"
printf 'e061cb1fa5ae1267f2f3bad83a569b31c5b7205728ac4c5e8611aeb2e687e476  %s\n' "$apk" |
  sha256sum --strict --check

# The catalog is part of the pinned APK. Verify the independently pinned model bytes before installation.
unzip -p "$apk" assets/index_v7.json | jq -er '
  .packs | .["translate-en-es", "translate-es-en", "translate-en-de", "translate-de-en"].files[]
  | [.url, .installPath] | @tsv
' > "$scratch/inputs.tsv"
model_digests="$PWD/config/offline-translator-models.sha256"
diff -u <(awk '{print $2}' "$model_digests" | LC_ALL=C sort) \
  <(cut -f2 "$scratch/inputs.tsv" | LC_ALL=C sort)
mkdir "$scratch/bin"
while IFS=$'\t' read -r url path; do
  [[ "$url" == https://offline-translator.davidv.dev/translation/* && "$path" =~ ^bin/[a-zA-Z0-9._-]+$ ]]
  "${curl[@]}" "$url" | gzip -dc > "$scratch/$path"
done < "$scratch/inputs.tsv"
(cd "$scratch" && sha256sum --strict --check "$model_digests")

export ANDROID_SERIAL=emulator-5554
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ||
      ",$(adb shell getprop ro.product.cpu.abilist | tr -d '\r')," != *,arm64-v8a,* ]]; then
  echo 'The translation fixture needs an Android emulator with ARM64 support' >&2
  exit 1
fi

adb install "$apk"
adb root
adb wait-for-device
[[ "$(adb shell id -u | tr -d '\r')" == 0 ]]
app_dir=/data/user/0/dev.davidv.translator
owner=$(adb shell stat -c '%u:%g' "$app_dir" | tr -d '\r')
[[ "$owner" =~ ^[0-9]+:[0-9]+$ ]]
adb shell mkdir -p "$app_dir/files/bin"
adb push "$scratch/bin/." "$app_dir/files/bin/"
adb shell chown -R "$owner" "$app_dir/files"
adb shell restorecon -RF "$app_dir/files"
if ! timeout 30s adb unroot; then
  # The transport can close while adbd is restarting.
  timeout 30s adb wait-for-device
  timeout 30s adb unroot
fi
timeout 30s adb wait-for-device
if [[ "$(timeout 30s adb shell id -u | tr -d '\r')" != 2000 ]]; then
  echo 'The emulator must return to the shell user before running translation tests' >&2
  exit 1
fi

case_name=dev.ipf.whitenoise.android.translation.MentionTranslationDeviceTest#mentionsLinksCodeAndShortcodesSurviveRealTranslation
printf '%s\n' "$case_name" > "$scratch/required.txt"
timeout --signal=INT --kill-after=30s 30m ./gradlew :app:connectedDevZapstoreDebugAndroidTest \
  "-Pandroid.testInstrumentationRunnerArguments.class=$case_name" --no-daemon --stacktrace
python3 scripts/check_instrumented_required_cases.py app/build/outputs/androidTest-results/connected \
  --required "$scratch/required.txt"
