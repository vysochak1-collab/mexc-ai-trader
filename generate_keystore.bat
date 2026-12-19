@echo off
echo Generating permanent Android Release Keystore for Play Protect & OTA Updates...
keytool -genkeypair -v -keystore release.jks -alias mexc_ai_key -keyalg RSA -keysize 2048 -validity 10000
echo.
echo Converting release.jks to Base64 (keystore_base64.txt)...
certutil -encode release.jks keystore_base64.txt
echo Done! Copy the Base64 content (without BEGIN/END lines) into GitHub Secret: KEYSTORE_BASE64
pause
