#!/usr/bin/env bash
set -e
if [ -f app/mexc_release.jks ] && [ "$1" != "--force" ]; then
  echo "Постійний ключ app/mexc_release.jks уже є, новий не потрібен."
  echo "З новим ключем Android не поставить оновлення поверх програми: її доведеться видалити й встановити знову."
  echo "Якщо це справді потрібно: bash generate_keystore.sh --force"
  exit 1
fi
echo "Generating permanent Android Release Keystore for Play Protect & OTA Updates..."
keytool -genkeypair -v -keystore release.jks -alias mexc_ai_key -keyalg RSA -keysize 2048 -validity 10000
base64 -w 0 release.jks > keystore_base64.txt 2>/dev/null || base64 release.jks | tr -d '\n' > keystore_base64.txt
echo "Done! Put contents of keystore_base64.txt into GitHub Secret KEYSTORE_BASE64."
