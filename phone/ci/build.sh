#!/usr/bin/env bash
# アップロード鍵を置いて APK と AAB を組み、その鍵で署名できたかを確かめる (phone/ で動かす)。
#   KEYSTORE_BASE64・UPLOAD_KEY_PASSWORD = 鍵 / UPLOAD_CERT = その証明書の SHA-256 (秘密ではない。Play Console の「アプリの署名」に出る値)
# 携帯に届く版の署名は Google が付け直すので、この鍵は Play に上げるときだけ使う。公開用と会社用で鍵を分ける
set -euo pipefail
trap 'rm -f employee/upload.keystore' EXIT
printf '%s' "$KEYSTORE_BASE64" | base64 -d > employee/upload.keystore
./gradlew :employee:assembleRelease :employee:bundleRelease
CERTS=$(keytool -printcert -jarfile employee/build/outputs/bundle/release/employee-release.aab)
grep -qF "SHA256: $UPLOAD_CERT" <<<"$CERTS"
