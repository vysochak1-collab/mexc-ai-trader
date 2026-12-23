@echo off
if exist app\mexc_release.jks if not "%~1"=="--force" (
  echo The permanent key app\mexc_release.jks already exists, a new one is not needed.
  echo With another key Android refuses to update the installed app: it has to be uninstalled first.
  echo To create it anyway run: generate_keystore.bat --force
  pause
  exit /b 1
)
echo Generating permanent Android Release Keystore for Play Protect & OTA Updates...
keytool -genkeypair -v -keystore release.jks -alias mexc_ai_key -keyalg RSA -keysize 2048 -validity 10000
echo.
echo Converting release.jks to Base64 (keystore_base64.txt)...
certutil -encode release.jks keystore_base64.txt
echo Done! Copy the Base64 content (without BEGIN/END lines) into GitHub Secret: KEYSTORE_BASE64
pause
