# MEXC AI Trader v25.6 ULTRA CORR-PRO (BTC Correlation Matrix + WS Intra-Hour Guard + Portfolio Beta Cap + 45 Optimal Mid-Cap)

Повноцінний Android + PC торговий термінал із потоковим **MEXC Futures WebSocket**, 4-ядерним самонавчальним ШІ (40 ознак), **просунутою системою BTC-кореляції**, справжньою дельтою Open Interest (`OI Delta 1H`), каузальною картою ліквідацій (`25x/10x`), `15m` Анти-ніж фільтром, активним супроводом угод (`TP1 45%`, ранній вихід, `15m Candle Reconciliation`), AI Авто-Режимом ринку та AI Ризик-Менеджментом.

## Що нового у v25.6 ULTRA CORR-PRO
- **Dual-Window BTC Correlation Matrix (`AiBrainEngine.kt`):**
  - Рахує вирівняні по часу `r24`, `r72`, захисний **`r_guard = max(r24, r72)`** (усуває хибні обходи після однієї аномальної свічки), асиметричну **Downside Beta (`β-`)**, **1H Lead-Lag кореляцію (`corrLag1`)** та 24-годинну відносну силу **`RS24`**.
  - Оновлює входи `28` (`max(r24, r72)`) і `29` (`β-`) наявного 40-ознакового 4-Core ШІ без додавання шумного окремого Corr-AI.
- **Live WebSocket Intra-Hour BTC Shock Guard (`HARD FILTER 2B`):** використовує живу ціну `BTCUSDT` із WebSocket проти `open` поточної 1H-свічки BTC — блокує контртрендові входи при `≥ 0.85%` та будь-які входи при `≥ 1.30%` на корельованих альтах (`r_guard ≥ 0.45`) ще до закриття години.
- **Lag-1h Catch-Up Protection & `S2 RS24` Filter:** блокує зустрічні входи на запізнілих монетах (`r_lag1 ≥ 0.16`) після годинного проливу BTC (`≥ 0.75%`), а на трендовій `S2` бере в LONG лише не-аутсайдерів (`RS24 ≥ -1.2%`) і в SHORT слабших за BTC (`RS24 ≤ +1.2%`).
- **Portfolio Net BTC-Beta Cap (`MonitorService.kt`, `SignalJournal.kt`):** обмежує сумарну експозицію `r_guard × β` відкритих угод в один бік порогом **`≤ 2.65`** (`≤ 1.85` при активному `DD Shield`), не допускаючи 3 одночасних `2x`-бета мем-позицій в одному напрямку.
- **Асиметричний `Downside Beta (β-)` ризик (`RiskManager.kt`):** на LONG автоматично зменшує ризик для високобетових монет (`β- > 1.35`, коефіцієнт `1.35 / β-`).
- **Оновлений пул 45 оптимальних Mid-Cap монет (`Models.kt`):** видалено найслабші `r > 0.80` BTC-клони (`STX, ORDI, RUNE, IMX, GRT, DYDX`), додано диверсифіковані ліквідні Mid-Cap пари (`KAS, CFX, CHZ, SUSHI, APE, ETHFI, ZK, ZRO, DYM, MANTA, AEVO, W, IO, BRETT, NEIRO, MEW, TURBO, FLOKI, BONK`).
