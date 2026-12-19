#!/usr/bin/env bash
set -e
echo "Generating permanent Android Release Keystore for Play Protect & OTA Updates..."
keytool -genkeypair -v -keystore release.jks -alias mexc_ai_key -keyalg RSA -keysize 2048 -validity 10000
base64 -w 0 release.jks > keystore_base64.txt 2>/dev/null || base64 release.jks | tr -d '\n' > keystore_base64.txt
echo "Done! Put contents of keystore_base64.txt into GitHub Secret KEYSTORE_BASE64."
