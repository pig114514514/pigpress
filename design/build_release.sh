#!/bin/bash
# 正式包一键打包 v1.47.34+（2026-10-11 备战定稿）
# 用法: bash build_release.sh [versionCode]   （不传参用 build.gradle 现值）
# 产物: dist/PigPress-v1.0.0-正式版-<vc>.apk（com.pigpress.core，正式签名）
set -e
cd /home/z/my-project/pigpress

VC=${1:-$(grep -o 'versionCode [0-9]*' app/build.gradle | awk '{print $2}')}
echo "▶ 打正式包 versionCode=$VC"

./gradlew assembleRelease -q --console=plain 2>&1 | tail -5
APK=app/build/outputs/apk/release/app-release.apk
[ -f "$APK" ] || { echo "❌ release APK 未产出"; exit 1; }

mkdir -p dist
OUT="dist/PigPress-v1.0.0-正式版-$VC.apk"
cp "$APK" "$OUT"

echo "▶ 验包："
/home/z/android-sdk/build-tools/34.0.0/aapt2 dump badging "$OUT" | grep -E "^package|^application-label"
echo "▶ 签名指纹（应为 b38603f4 开头）:"
/home/z/android-sdk/build-tools/34.0.0/apksigner verify --print-certs "$OUT" | grep -o "[0-9a-f]\{16\}" | head -1
ls -la "$OUT"
echo "✅ 完成: $OUT"
