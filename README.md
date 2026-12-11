# MEXC AI Trader v24.0 PRO (3-Core AI + v22.0 Portfolio Filters + Modern UI + OTA + PC Bridge)

Повноцінний Android + PC торговий термінал із 3-ядерним самонавчальним ШІ, повним набором фільтрів ядра v22.0, живим графіком, плаваючим віджетом поверх додатку MEXC та автоматичним оновленням через GitHub Releases.

## Що нового у v24.0 PRO
- **3-Core AI (AdaGrad L2 + 8-Interaction Nonlinear Ensemble + Ridge EV-Scorer + Empirical-Bayes Experts):** із Cost-Sensitive градієнтом (штраф LOSS 2.4x) для стабільної калібровки ймовірностей на асиметричному TP/SL.
- **Zero-Leak Closed Bars:** індикатори 1H/4H/BTC рахуються строго по закритих свічках (виправлено витік незакритої поточної свічки).
- **Повні фільтри портфеля v22.0:** Priority Top-7/Day ранжування, Max 6 Active Slots, Max 3 Same-Direction Guard, Drawdown Shield (`-3.5R` або 3 стопи поспіль), NY_OPEN Gate (`+0.035`), Strict Maker Penetration Fill (`0.05%`) + 15m TTL.
- **Сучасний інтерфейс:** оновлений темний фінтех-дизайн, телеметрія ризику, Volume + Zoom + Live-ціна на графіку, крива Live Equity (R).
- **Оновлення OTA без конфліктів:** використовує той самий постійний Release Keystore (`app/mexc_release.jks`), підтримує як Public, так і Private GitHub-репозиторії (через опціональний GitHub Token).
- **Максимальне очищення під Google Play Protect:** прибрано `REQUEST_INSTALL_PACKAGES`, `WAKE_LOCK`, `ACCESS_WIFI_STATE`, відкритий `root_files` у `FileProvider` та сканування додатків; увімкнено `allowBackup=false`, жорсткий WebView і LAN-фільтр ПК-сервера.
