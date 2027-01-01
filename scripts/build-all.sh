#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$(cd "${ROOT_DIR}/.." && pwd)"
SDK_DIR="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${SDK_DIR}/build-tools/35.0.0"

VERSION="v0.1.1"
ZIP_NAME="NoZygiskShizuku-${VERSION}-ksu.zip"
APK_NAME="NoZygiskShizuku-TestApp-${VERSION}.apk"
SRC_NAME="NoZygiskShizuku-src-${VERSION}.tar.gz"

echo "=== [1/4] Building server.dex and test-app release APK ==="
(cd "${ROOT_DIR}" && gradle --no-daemon :server:buildDex :test-app:assembleRelease)

echo "=== [2/4] Aligning and signing Test App APK ==="
KEYSTORE="${ROOT_DIR}/build/nzs-test-signing.jks"
mkdir -p "${ROOT_DIR}/build"
if [ ! -f "${KEYSTORE}" ]; then
  keytool -genkeypair \
    -v \
    -keystore "${KEYSTORE}" \
    -storetype JKS \
    -alias nzs-test \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass android \
    -keypass android \
    -dname "CN=NoZygiskShizuku Test,O=NoZygiskShizuku,C=CN"
fi

RAW_APK="${ROOT_DIR}/test-app/build/outputs/apk/release/test-app-release-unsigned.apk"
ALIGNED_APK="${ROOT_DIR}/build/test-app-aligned.apk"
SIGNED_APK="${OUT_DIR}/${APK_NAME}"

"${BUILD_TOOLS}/zipalign" -p -f 4 "${RAW_APK}" "${ALIGNED_APK}"
"${BUILD_TOOLS}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-key-alias nzs-test \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "${SIGNED_APK}" \
  "${ALIGNED_APK}"

echo "=== [3/4] Packaging KernelSU module ZIP ==="
STAGE="${ROOT_DIR}/build/module-stage"
rm -rf "${STAGE}"
mkdir -p "${STAGE}"
cp -a "${ROOT_DIR}/module/." "${STAGE}/"
cp -f "${ROOT_DIR}/server/build/outputs/server.dex" "${STAGE}/server.dex"
cp -f "${ROOT_DIR}/LICENSE" "${STAGE}/LICENSE"
cp -f "${ROOT_DIR}/NOTICE" "${STAGE}/NOTICE"

chmod 0755 "${STAGE}/customize.sh" "${STAGE}/service.sh" "${STAGE}/action.sh" \
  "${STAGE}/hotinstall.sh" "${STAGE}/uninstall.sh" "${STAGE}/emulated-soft-reboot.sh" \
  "${STAGE}/control.sh" "${STAGE}/META-INF/com/google/android/update-binary"
chmod 0644 "${STAGE}/module.prop" "${STAGE}/server.dex" "${STAGE}/LICENSE" "${STAGE}/NOTICE" \
  "${STAGE}/webroot/index.html" "${STAGE}/META-INF/com/google/android/updater-script"

rm -f "${OUT_DIR}/${ZIP_NAME}"
(cd "${STAGE}" && zip -r9 "${OUT_DIR}/${ZIP_NAME}" .)

echo "=== [4/4] Packaging clean source archive ==="
rm -f "${OUT_DIR}/${SRC_NAME}"
tar -czf "${OUT_DIR}/${SRC_NAME}" \
  -C "${OUT_DIR}" \
  --exclude='NoZygiskShizuku/build' \
  --exclude='NoZygiskShizuku/*/build' \
  --exclude='NoZygiskShizuku/.gradle' \
  --exclude='NoZygiskShizuku/local.properties' \
  --exclude='*.jks' \
  --exclude='*.keystore' \
  NoZygiskShizuku

echo "=== Build Complete ==="
ls -lh "${OUT_DIR}/${ZIP_NAME}" "${OUT_DIR}/${APK_NAME}" "${OUT_DIR}/${SRC_NAME}"
