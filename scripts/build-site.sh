#!/usr/bin/env bash
# 紹介ページを組み立てる。site/ の中身を出力先の直下に、アプリの画面・アイコン・OGP の画像（fastlane の ja-JP の images）を
# 出力先の images/ にコピーする。Workers Builds と CI が同じこのスクリプトを呼ぶ。
# 使い方: scripts/build-site.sh [出力先]   （既定は _site。出力先は空にしてから作る）
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
images="$root/fastlane/metadata/android/ja-JP/images"
out=${1:-_site}
mkdir -p "$out"
out=$(cd "$out" && pwd)
# 出力先は中身を消すので、repo そのもの・その親と、repo の中の _site 以外は断る
case "$root/" in "${out%/}/"*) echo "出力先が不正: $out" >&2; exit 2;; esac
case "$out" in
  "$root/_site"|"$root/_site/"*) ;;
  "$root/"*) echo "出力先が不正（repo の中は _site だけ）: $out" >&2; exit 2;;
esac
find "$out" -mindepth 1 -delete
cp -R "$root/site/." "$out/"
mkdir -p "$out/images"
cp "$images"/phoneScreenshots/{1,2,3,4}.png "$images/icon.png" "$images/featureGraphic.png" "$out/images/"
