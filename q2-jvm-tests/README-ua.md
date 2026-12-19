# JVM-стенд для порту Q2*

Перевіряє Kotlin-код Q2* (`Q2Engine.kt`, `Q2Glue.kt`) разом із **реальними** класами застосунку (`Models`, `RiskManager`, `SignalJournal`, `TelegramNotifier`, `AssetFilter`, `AiBrainEngine`…) на звичайній JVM, без Android SDK.

```bash
gradle test                                   # проєкт лежить у корені застосунку, поруч із app/
gradle test -PappSrc=/шлях/до/app/src/main/java
```

Потрібні Gradle 8.x і JDK 17+; перший запуск завантажує плагін Kotlin, `org.json` та JUnit. Код компілюється з мовним рівнем Kotlin 1.9 (так збирається застосунок).

* `src/main/java/android/content/` — заглушки `Context` і `SharedPreferences` (пам'ять замість диска).
* `src/main/kotlin/…/AppRuntimeStub.kt` — мінімальна заглушка `AppRuntime`; справжні `AppRuntime`, сервіси, активність і WebSocket у стенд не входять (див. `build.gradle.kts`).
* `src/test/kotlin/…` — 84 тести: паритет із Python-сканером, юніт-тести, планувальник, склейка, інтеграція з журналом і Telegram.
* `src/test/resources/q2/` — реальні 1H-свічки MEXC (16 монет, 4 вікна), очікувані результати Python-сканера на них і дві справжні відповіді API MEXC. Файли створюють `tools/android_fixtures.py` і `tools/android_kline_fixture.py` у репозиторії mexc-futures-lab (за пакетом даних і живим API відповідно).

Стенд не замінює збірку APK: `MonitorService`, `FloatingSignalService`, `chart_ui.html` він не перевіряє.
