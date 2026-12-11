# MEXC AI Trader v23 (Android + GitHub OTA + Floating MEXC Overlay + PC PiP Bridge)

Автономний Android-додаток на базі перевіреного ядра **v22.0 Core (1H/4H + Funding + L2 Order Book + 3-Core Strategies)** із самонавчанням у реальному часі, фоновим моніторингом, плаваючим віджетом поверх додатку MEXC, Telegram-сповіщеннями та трансляцією на ПК.

## Основні можливості
- **Оновлення прямо з телефону (GitHub OTA):** автоматична збірка APK через `.github/workflows/build-apk.yml` та перевірка/встановлення релізів кнопкою «🔄 Перевірити оновлення».
- **Фоновий режим (`ForegroundService`):** працює з вимкненим екраном, відстежує всі сигнали на `WIN/LOSS` та оновлює ваги ШІ.
- **Кнопка «🚀 MEXC + Плаваючий віджет»:** відкриває офіційний Android-додаток MEXC і запускає поверх нього пересувну іконку/картку з Maker-входом, TP, SL, стратегією, сесією, копіюванням цін і кнопками «✅ Зайшов» / «🏁 Вийшов».
- **Реальний графік (15m / 1H / 4H / 1D):** реальні свічки MEXC/Binance Futures, EMA20/50, лінії Maker/TP/SL. При натисканні **«✅ ЗАЙТИ В УГОДУ»** прямо на графіку відображається **Стратегія** та **Торгова сесія**, і запис одразу потрапляє в `ai_experience_log.jsonl`.
- **Портативний досвід ШІ:** експорт/імпорт на інший телефон (окремим `.json`-пакетом із вагою моделі + журналом угод) або збереження `v22_android_core_brain.json` у `app/src/main/assets/` для вшивання прямо в APK.
- **Трансляція на ПК + Міні-вкладка поверх вікон:** телефон піднімає локальний сервер `http://<IP-телефону>:8765`. У Chrome на ПК кнопка **«🪟 Міні-вкладка поверх вікон»** відкриває пересувне міні-вікно (Document Picture-in-Picture) поверх MEXC/TradingView.

## Як розгорнути на GitHub за 3 хвилини
1. Створіть репозиторій `mexc-ai-trader` на GitHub (наприклад `https://github.com/vysochak1-collab/mexc-ai-trader`).
2. Розпакуйте архів і завантажте всі файли в гілку `main` (включно з папкою `.github/workflows/build-apk.yml`).
3. Відкрийте вкладку **Actions** — GitHub автоматично збере APK і опублікує його в **Releases**.

## Підпис Release Keystore (для Google Play Protect та стабільних OTA-оновлень)
Щоб Android не видавав попереджень про непідписаний debug-додаток і щоб оновлення з телефону встановлювалися поверх старої версії без видалення даних:
1. Запустіть `generate_keystore.bat` (Windows) або `generate_keystore.sh` (Linux/Mac) на ПК — створиться ваш постійний ключ `release.jks` та `keystore_base64.txt`.
2. У GitHub репозиторії перейдіть у **Settings → Secrets and variables → Actions → New repository secret** і додайте 4 секрети:
   - `KEYSTORE_BASE64` — вміст `keystore_base64.txt` (одним рядком без `BEGIN/END CERTIFICATE`)
   - `KEYSTORE_PASSWORD` — пароль сховища
   - `KEY_ALIAS` — `mexc_ai_key`
   - `KEY_PASSWORD` — пароль ключа
3. Перезапустіть workflow у **Actions** — GitHub збере підписаний `Release APK`.
