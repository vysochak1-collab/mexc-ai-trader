# MEXC AI Trader v25.5 ULTRA WS (Real-Time MEXC Futures WebSocket + 4-Core 40-Feature AI)

Повноцінний Android + PC торговий термінал із потоковим **MEXC Futures WebSocket (`wss://contract.mexc.com/edge`)** + автоматичним резервом **Binance Futures WS** та 15с REST fallback, 4-ядерним самонавчальним ШІ (40 ознак), справжньою дельтою Open Interest (`OI Delta 1H`), каузальною картою ліквідацій (`25x/10x`), `15m` Анти-ніж фільтром, активним супроводом угод (`TP1 45%`, ранній вихід, `15m Candle Reconciliation`), AI Авто-Режимом ринку та AI Ризик-Менеджментом.

## Що нового у v25.5 ULTRA WS
- **`MexcWebSocketClient.kt` (OkHttp 4.12):**
  - Підписка на загальноринковий потік `sub.tickers` + високочастотні `sub.ticker` для відкритих угод, `BTCUSDT` та активного графіка.
  - Миттєва (субсекундна) реакція на **Maker Fill**, **TP1 (+1.3R)**, **TP / SL**, **ранній вихід** і потоковий запис `holdVol` у RAM для точної **`OI Delta 1H`**.
  - Офіційний heartbeat `{"method":"ping"}` кожні `18 с`, watchdog на `45 с`, експоненціальний реконект (`2→4→8→15→30 с`), авто-резерв на `Binance Futures WS` і миттєвий запуск `15m Candle Reconciliation` після обривів > 60 с.
- **Економія батареї та трафіку:**
  - При активному WebSocket фоновий трекер переходить із 15с REST-опитування в енергоощадний 60с режим housekeeping (на ~88% менше HTTPS-запитів та пробуджень радіомодуля).
  - Живий графік отримує тіки напряму з WebSocket (замість 3с REST-опитування), а перемальовка UI тротлиться до 1.5 с (критичні події доставляються миттєво).
  - Lock-free `ConcurrentHashMap` без `.clear()` і без копіювання мапи на кожному тіку — нульове навантаження на GC.
