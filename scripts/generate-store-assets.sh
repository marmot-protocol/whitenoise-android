#!/usr/bin/env bash

set -euo pipefail

repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
image_dir="$repo_dir/fastlane/metadata/android/en-US/images"

if ! command -v magick >/dev/null 2>&1; then
  echo "error: ImageMagick 7 ('magick') is required to generate store assets" >&2
  exit 1
fi

mkdir -p "$image_dir"

# Google Play requires a 512 px 32-bit PNG icon. Composite both adaptive layers,
# then crop the 108dp canvas to its central 72dp viewport (288 of 432 px), removing
# launcher bleed before scaling. Store surfaces apply their own outer mask.
magick \
  "$repo_dir/app/src/main/res/mipmap-xxxhdpi/ic_launcher_background.png" \
  "$repo_dir/app/src/main/res/mipmap-xxxhdpi/ic_launcher_foreground.png" \
  -composite -gravity center -crop 288x288+0+0 +repage -filter Lanczos -resize 512x512 \
  PNG32:"$image_dir/icon.png"

# Play requires a 1024x500 opaque feature graphic. The SVG uses the app's Manrope
# fonts and embeds the curated conversations screenshot by a path relative to
# store-assets, so render it from there with a fontconfig that adds the app fonts.
temporary_dir="$(mktemp -d -t whitenoise-feature.XXXXXX)"
trap 'rm -rf "$temporary_dir"' EXIT
cat >"$temporary_dir/fonts.conf" <<FONTS
<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "fonts.dtd">
<fontconfig>
  <include ignore_missing="yes">/etc/fonts/fonts.conf</include>
  <dir>$repo_dir/app/src/main/res/font</dir>
  <cachedir>$temporary_dir/cache</cachedir>
</fontconfig>
FONTS
(
  cd "$repo_dir/store-assets"
  FONTCONFIG_FILE="$temporary_dir/fonts.conf" magick \
    -background white feature-graphic.svg \
    -alpha remove -alpha off -resize 1024x500! -strip -depth 8 \
    PNG24:"$image_dir/featureGraphic.png"
)

# Phone screenshots are curated source assets. Never overwrite or regenerate them.
echo "Generated icon and feature graphic in $image_dir; curated screenshots preserved"
