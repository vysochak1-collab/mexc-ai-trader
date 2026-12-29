package com.mexcai.trader

import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs

class FloatingSignalService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var expanded = true
    private var bodyContainer: LinearLayout? = null
    private var titleText: TextView? = null
    private var metaText: TextView? = null
    private var livePriceText: TextView? = null
    private var marginRow: TextView? = null
    private var riskRow: TextView? = null
    private var entryRow: TextView? = null
    private var tp1Row: TextView? = null
    private var tp2Row: TextView? = null
    private var tpRow: TextView? = null
    private var slRow: TextView? = null
    private var partialTpBtn: TextView? = null
    private var enterBtn: TextView? = null
    private var exitBtn: TextView? = null
    private var prevBtn: TextView? = null
    private var nextBtn: TextView? = null
    private var pagerTxt: TextView? = null
    private var toggleBtn: TextView? = null

    private var currentSignal: SignalRecord? = null
    /** v28.20: set instead of [currentSignal] while a stock is on the screen. */
    private var currentStock: StockTrade? = null

    private val stateListener: () -> Unit = {
        mainHandler.post { refreshOverlayData() }
    }

    private val periodicRefresh = object : Runnable {
        override fun run() {
            refreshOverlayData()
            mainHandler.postDelayed(this, 3000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppRuntime.ensureInit(this)
        AppRuntime.listeners.add(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            stopSelf()
            return START_NOT_STICKY
        }
        val sigId = intent?.getStringExtra(EXTRA_SIGNAL_ID)
        if (!sigId.isNullOrBlank()) {
            AppRuntime.selectedOverlaySignalId = sigId
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Надайте дозвіл «Поверх інших додатків»", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        if (rootView == null) {
            createOverlayView()
            mainHandler.post(periodicRefresh)
        }
        refreshOverlayData()
        return START_STICKY
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun createOverlayView() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(90)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#F00A1020", "#38BDF8", 16)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            elevation = dp(10).toFloat()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleText = TextView(this).apply {
            text = "⚡ ${ExchangeConfig.displayName(AppRuntime.activeExchange())} AI v${BuildConfig.VERSION_NAME} PRO-3"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(8), 0)
            // With a large phone font the name wraps to the next line; before, the buttons were pushed off the screen
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        toggleBtn = TextView(this).apply {
            text = "−"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundedBg("#162238", "#2B3D5E", 8)
            setOnClickListener {
                expanded = !expanded
                bodyContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
                text = if (expanded) "−" else "+"
            }
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#F87171"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundedBg("#2B1218", "#7F1D1D", 8)
            setOnClickListener { stopSelf() }
        }

        prevBtn = TextView(this).apply {
            text = "◀"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = roundedBg("#162238", "#2B3D5E", 7)
            setOnClickListener {
                AppRuntime.cycleOverlaySignal(-1)
                refreshOverlayData()
            }
        }
        pagerTxt = TextView(this).apply {
            text = "1/1"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(5), 0, dp(5), 0)
        }
        nextBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = roundedBg("#162238", "#2B3D5E", 7)
            setOnClickListener {
                AppRuntime.cycleOverlaySignal(+1)
                refreshOverlayData()
            }
        }

        val spacer1 = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), dp(1)) }
        val spacer2 = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), dp(1)) }

        header.addView(titleText)
        header.addView(prevBtn)
        header.addView(pagerTxt)
        header.addView(nextBtn)
        header.addView(spacer1)
        header.addView(toggleBtn)
        header.addView(spacer2)
        header.addView(closeBtn)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }

        metaText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = "Стратегія • Сесія"
        }

        livePriceText = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, dp(5))
        }

        // v28.17: the sum to put stands on a row of its own; it was lost in the middle of a long line
        marginRow = makeCopyableRow("#FBBF24") {
            currentStock?.let { copyText(String.format(Locale.US, "%.2f", it.marginUsd), "Маржа (USDT)") }
            currentSignal?.let { if (it.marginUsdt > 0.0) copyText(String.format(Locale.US, "%.2f", it.marginUsdt), "Маржа (USDT)") }
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        riskRow = makeCopyableRow("#E2E8F0") {
            currentStock?.let { copyText(String.format(Locale.US, "%.2f", it.sizeUsd), "Розмір позиції (USDT)") }
            currentSignal?.let {
                val sz = String.format(Locale.US, "%.2f", it.positionSizeUsdt)
                copyText(sz, "Розмір позиції (USDT)")
            }
        }
        entryRow = makeCopyableRow("#38BDF8") {
            currentStock?.let { copyText(StockFmt.px(if (it.own) it.ownEntry else it.entry, it.scale), "Вхід") }
            currentSignal?.let { copyText(fmtPrice(it.makerEntryPrice), "Вхід") }
        }
        tp1Row = makeCopyableRow("#FBBF24") {
            currentStock?.let { if (it.exitLevel > 0.0) copyText(StockFmt.px(it.exitLevel, it.scale), "Вечірній рівень") }
            currentSignal?.let { if (it.tp1Price > 0.0) copyText(fmtPrice(it.tp1Price), "TP1") }
        }.apply { visibility = View.GONE }
        tp2Row = makeCopyableRow("#38BDF8") {
            currentSignal?.let { if (it.tp2Price > 0.0) copyText(fmtPrice(it.tp2Price), "TP2") }
        }.apply { visibility = View.GONE }
        tpRow = makeCopyableRow("#00E676") {
            currentStock?.let { copyText(StockFmt.px(if (it.own) it.ownTake else it.take, it.scale), "Take Profit") }
            currentSignal?.let {
                // Turtle-C4 has no fixed take profit; copying "0" as one was misleading
                if (it.tpPrice > 0.0) copyText(fmtPrice(it.tpPrice), "Take Profit")
                else Toast.makeText(this@FloatingSignalService, "Фіксованого TP немає: вихід лише по стопу", Toast.LENGTH_SHORT).show()
            }
        }
        slRow = makeCopyableRow("#F87171") {
            currentStock?.let { copyText(StockFmt.px(if (it.own) it.ownStop else it.stop, it.scale), "Stop Loss") }
            currentSignal?.let { copyText(fmtPrice(it.effectiveSlPrice()), "Stop Loss") }
        }

        partialTpBtn = TextView(this).apply {
            text = "💰 Зафіксував TP1 (SL→БУ)"
            setTextColor(Color.parseColor("#1A1002"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedBg("#FBBF24", "#F59E0B", 9)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
            visibility = View.GONE
            setOnClickListener {
                val sig = currentSignal ?: return@setOnClickListener
                val step = if (sig.pyramidTriggered && !sig.pyramid2Triggered) 2 else 1
                val live = AppRuntime.getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice
                AppRuntime.ioExecutor.execute {
                    AppRuntime.confirmUserPyramid(sig.id, step, live)
                    mainHandler.post {
                        Toast.makeText(
                            this@FloatingSignalService,
                            if (step == 2) "🚀 Піраміду 2 (+35%) підтверджено" else "🔥 Піраміду 1 (+50%) підтверджено",
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshOverlayData()
                    }
                }
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }

        enterBtn = TextView(this).apply {
            text = "✅ Зайшов"
            setTextColor(Color.parseColor("#041E11"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg("#00E676", "#00E676", 9)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                currentStock?.let { t -> stockAction { AppRuntime.stocks.confirmEntry(t.id, 0.0) } }
                val sig = currentSignal ?: return@setOnClickListener
                val live = if (ExchangeConfig.normalize(sig.exchange) == AppRuntime.activeExchange()) (AppRuntime.getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice) else sig.entryPrice
                AppRuntime.ioExecutor.execute {
                    val entryErr = AppRuntime.validateUserEntry(sig, live)
                    if (entryErr != null) {
                        mainHandler.post {
                            Toast.makeText(this@FloatingSignalService, entryErr, Toast.LENGTH_LONG).show()
                        }
                    } else {
                        AppRuntime.confirmUserEntry(sig, live)
                        mainHandler.post {
                            Toast.makeText(
                                this@FloatingSignalService,
                                "✅ Вхід ${sig.aiLeverage}x: ${sig.symbol} (${sig.strategy} | ${sig.session})",
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshOverlayData()
                        }
                    }
                }
            }
        }

        exitBtn = TextView(this).apply {
            text = "🏁 Вийшов"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg("#EF4444", "#F87171", 9)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                currentStock?.let { t -> stockAction { AppRuntime.stocks.confirmExit(t.id, 0.0) } }
                val sig = currentSignal ?: return@setOnClickListener
                val live = if (ExchangeConfig.normalize(sig.exchange) == AppRuntime.activeExchange()) (AppRuntime.getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice) else sig.entryPrice
                AppRuntime.ioExecutor.execute {
                    val res = AppRuntime.confirmUserExit(sig.id, live)
                    mainHandler.post {
                        if (res != null) {
                            Toast.makeText(
                                this@FloatingSignalService,
                                "🏁 Вихід: ${res.status} (${String.format(Locale.US, "%.2f", res.pnlPct)}%) • ШІ оновлено",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        refreshOverlayData()
                    }
                }
            }
        }

        btnRow.addView(enterBtn)
        btnRow.addView(exitBtn)

        body.addView(metaText)
        body.addView(livePriceText)
        body.addView(marginRow)
        body.addView(riskRow)
        body.addView(entryRow)
        body.addView(tpRow)
        body.addView(slRow)
        body.addView(tp1Row)
        body.addView(tp2Row)
        body.addView(partialTpBtn)
        body.addView(btnRow)

        bodyContainer = body
        root.addView(header)
        root.addView(body)

        attachDragListener(header)
        attachDragListener(root)

        rootView = root
        try {
            windowManager?.addView(root, params)
        } catch (_: Exception) {
        }
    }

    private fun makeCopyableRow(colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            setTextColor(Color.parseColor(colorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = roundedBg("#131E33", "#253450", 7)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun attachDragListener(target: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        target.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        lp.x = initX + dx
                        lp.y = initY + dy
                        try {
                            windowManager?.updateViewLayout(rootView, lp)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && target == titleText) {
                        expanded = !expanded
                        bodyContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
                        toggleBtn?.text = if (expanded) "−" else "+"
                    }
                    moved
                }
                else -> false
            }
        }
    }

    /** The answer of the "Акції" tab is shown over the exchange, and the widget is renewed at once. The desk takes a fresh price by itself. */
    private fun stockAction(action: () -> String) {
        AppRuntime.ioExecutor.execute {
            val msg = try { action() } catch (e: Exception) { "Помилка: ${e.message}" }
            mainHandler.post {
                if (msg.isNotBlank()) Toast.makeText(this@FloatingSignalService, msg, Toast.LENGTH_LONG).show()
                refreshOverlayData()
            }
        }
    }

    private fun showPager() {
        val (at, total) = AppRuntime.getOverlayPositionInfo()
        pagerTxt?.text = "$at/$total"
        val v = if (total > 1) View.VISIBLE else View.GONE
        prevBtn?.visibility = v
        pagerTxt?.visibility = v
        nextBtn?.visibility = v
    }

    /** The second line has its own colour. */
    private fun twoLines(first: String, second: String, colorHex: String): CharSequence = SpannableStringBuilder(first).apply {
        if (second.isNotEmpty()) {
            append("\n")
            append(second, ForegroundColorSpan(Color.parseColor(colorHex)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun showButtons(enter: Boolean, exit: Boolean) {
        enterBtn?.visibility = if (enter) View.VISIBLE else View.GONE
        exitBtn?.visibility = if (exit) View.VISIBLE else View.GONE
        (enterBtn?.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = if (exit) dp(6) else 0
    }

    /** v28.20: a stock, signal or open position, in the same rows as a crypto signal. */
    private fun showStock(t: StockTrade) {
        val desk = AppRuntime.stocks
        val now = System.currentTimeMillis()
        val live = desk.priceOf(t.symbol)
        val p = { v: Double -> StockFmt.px(v, t.scale) }
        val base = if (t.own) t.ownEntry else t.entry
        val late = !t.own && live > 0.0 && t.side * (live - t.validTo) > 0.0
        val g = if (t.ownOpen) desk.guide(t, live, now) else null

        titleText?.text = twoLines("${t.ticker} ${StockTexts.dirMark(t.side)} ${t.leverage}x", "💰 ${if (t.own) "Маржа" else "Ставити"} ${PriceFmt.usd(t.marginUsd)}", "#FBBF24")
        metaText?.text = if (g != null) {
            val tone = when (g.code) { StockGuide.CLOSE, StockGuide.CHECK, StockGuide.NEAR_STOP -> "#F87171"; StockGuide.NEAR_TAKE -> "#FBBF24"; else -> "#00E676" }
            twoLines("📈 АКЦІЇ MEXC • ✅ В УГОДІ, ${if (g.held == 0) "день входу" else "сесія ${g.held} з ${StockEngine.MAX_SESSIONS}"}", g.title, tone)
        } else {
            twoLines("📈 АКЦІЇ MEXC • ${t.name.ifBlank { t.symbol.removeSuffix("_USDT") }}",
                if (late) "⛔ Не доганяй: чекай повернення до ${p(t.validTo)}" else "⚡ РИНКОВИЙ ВХІД ЗАРАЗ, до ${StockTexts.time(t.validUntil)}", if (late) "#F87171" else "#00E676")
        }

        val pct = if (live <= 0.0) 0.0 else if (t.own) t.ownPct(live) else t.side * (live / base - 1.0) * 100.0
        livePriceText?.text = when {
            !AppRuntime.scannerRunning.get() -> "⚠️ Сканер вимкнено: ціна не оновлюється"
            live <= 0.0 -> "Live: немає ціни"
            t.own -> "Live: ${p(live)}  (${StockTexts.pct2(pct)} • ${if (pct >= 0.0) "+" else "-"}${PriceFmt.usd(abs(t.ownUsd(live)))})"
            else -> "Live: ${p(live)}  (${StockTexts.pct2(pct)})"
        }
        livePriceText?.setTextColor(Color.parseColor(if (late || !AppRuntime.scannerRunning.get()) "#FBBF24" else if (pct >= 0.0) "#00E676" else "#F87171"))

        marginRow?.visibility = View.VISIBLE
        marginRow?.text = "💰 Маржа: ${PriceFmt.usd(t.marginUsd)}  📋"
        riskRow?.text = "⚖️ ${t.leverage}x | Позиція ${PriceFmt.usd(t.sizeUsd)} | ${StockTexts.qty(t)}  📋" + if (t.tooSmall) "\n⚠️ Менше за мінімальний ордер" else ""
        entryRow?.text = if (t.own) "⚡ Вхід: ${p(t.ownEntry)}  📋"
            else "⚡ РИНОК: ${p(t.entry)}, ${if (t.side > 0) "не дорожче" else "не дешевше"} ${p(t.validTo)}  📋"
        val stop = if (t.own) t.ownStop else t.stop
        val take = if (t.own) t.ownTake else t.take
        fun money(price: Double) = if (t.own) t.ownUsd(price) else t.sizeUsd * t.side * (price / base - 1.0)
        tpRow?.text = "🎯 TP (лімітка): ${p(take)}  +${PriceFmt.usd(abs(money(take)))}  📋"
        slRow?.text = "🛑 SL (Stop-Market): ${p(stop)}  -${PriceFmt.usd(abs(money(stop)))}  📋"
        tp1Row?.visibility = if (g != null && g.eveningShort.isNotBlank()) View.VISIBLE else View.GONE
        tp1Row?.text = "🌙 ${g?.eveningShort.orEmpty()}" + if (t.exitLevel > 0.0) "  📋" else ""
        tp2Row?.visibility = View.GONE
        partialTpBtn?.visibility = View.GONE
        showButtons(enter = !t.own, exit = t.own)
    }

    private fun refreshOverlayData() {
        val item = AppRuntime.getOverlayItem()
        val sig = item?.signal
        currentSignal = sig
        currentStock = item?.stock
        showPager()
        // Nothing to show: no empty rows and no buttons that would do nothing
        val rows = if (item == null) View.GONE else View.VISIBLE
        tpRow?.visibility = rows
        slRow?.visibility = rows
        item?.stock?.let { showStock(it); return }
        showButtons(enter = sig != null, exit = sig != null)
        if (sig == null) {
            titleText?.text = "⚡ ${ExchangeConfig.displayName(AppRuntime.activeExchange())} AI • Очікування"
            metaText?.text = "Сесія: ${AppRuntime.brain.detectCurrentSession()}"
            livePriceText?.text = "Активних сигналів поки немає"
            livePriceText?.setTextColor(Color.parseColor("#E2E8F0"))
            marginRow?.visibility = View.GONE
            riskRow?.text = "Депозит: $${String.format(Locale.US, "%.0f", AppRuntime.prefs.load().depositUsdt)} • Очікування"
            entryRow?.text = if (AppRuntime.scannerRunning.get()) AppRuntime.stocks.waitText().ifBlank { "Сканер працює, чекаю на сигнал" } else "Запустіть сканер у додатку"
            tp1Row?.visibility = View.GONE
            tp2Row?.visibility = View.GONE
            partialTpBtn?.visibility = View.GONE
            tpRow?.text = ""
            slRow?.text = ""
            return
        }

        val live = if (ExchangeConfig.normalize(sig.exchange) == AppRuntime.activeExchange()) (AppRuntime.getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice) else sig.entryPrice
        val base = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else if (sig.makerFilled) sig.makerEntryPrice else sig.entryPrice
        val pnlPct = if (base > 0.0) {
            if (sig.direction == "LONG") ((live - base) / base) * 100.0 else ((base - live) / base) * 100.0
        } else 0.0

        val dirTag = if (sig.direction == "LONG") "🟢 LONG" else "🔴 SHORT"
        val aiPct = String.format(Locale.US, "%.1f%%", sig.aiProb * 100.0)
        val evSign = if (sig.expectedEvR >= 0.0) "+" else ""
        val evTxt = "$evSign${String.format(Locale.US, "%.2f", sig.expectedEvR)}R"
        val settings = AppRuntime.prefs.load()
        val sized = if (sig.positionSizeUsdt <= 0.0) {
            val dd = AppRuntime.journal.getDdBrakeStatus(settings)
            val es = AppRuntime.journal.getEngineState(sig.strategy)
            sig.withRiskPlan(RiskManager.calculateForSignal(sig, settings, dd, es))
        } else sig
        currentSignal = sized

        // Two lines: the second one is the sum to put, seen in the collapsed widget as well
        val stake = if (sized.marginUsdt > 0.0) "💰 ${if (sized.entryIsOpen()) "Ставити" else "Маржа"} ${PriceFmt.usd(sized.marginUsdt)}" else ""
        titleText?.text = twoLines("${sized.symbol} $dirTag ${sized.aiLeverage}x", stake, "#FBBF24")

        val statusBadge = when {
            sized.userEntered -> "✅ В УГОДІ"
            sized.makerFilled -> "🤖 АВТО-СУПРОВІД"
            else -> sized.status
        }
        val rTxt = String.format(Locale.US, "%.2f", sized.effectiveBtcCorr()) + "/β-" + String.format(Locale.US, "%.1f", sized.btcBetaDown)
        val rrBadge = if (sized.isFlush24hStrategy()) "🌊 24H" else if (sized.isInBreakeven()) "🔓 БУ" else "📈 Трейл"
        val regBadge = MarketRegimeSnapshot.shortBadge(sized.marketRegime)
        val advPart = if (sized.tradeAdvisory.isNotBlank()) "\n${sized.tradeAdvisory}" else ""
        val exTag = ExchangeConfig.displayName(sized.exchange)
        val timingLine = if (!sized.userEntered && sized.status == "TRACKING" && sized.entryTimingLabel.isNotBlank()) {
            "\n${sized.entryTimingLabel}"
        } else ""
        metaText?.text = "🏛 $exTag • 🎯 ${sized.strategy} [$rrBadge • $regBadge] | EV $evTxt\n🕒 ${sized.session} • BTC r=$rTxt • OI ${String.format(Locale.US, "%+.1f", sized.oiDeltaPct)}% • $statusBadge$advPart$timingLine"

        val sign = if (pnlPct >= 0) "+" else ""
        val pnlUsdt = sized.positionSizeUsdt * (pnlPct / 100.0)
        val uSign = if (pnlUsdt >= 0) "+" else "-"
        livePriceText?.text = "Live: ${fmtPrice(live)}  (${sign}${String.format(Locale.US, "%.2f", pnlPct)}% • ${uSign}$${String.format(Locale.US, "%.2f", kotlin.math.abs(pnlUsdt))})"
        livePriceText?.setTextColor(Color.parseColor(if (pnlPct >= 0) "#00E676" else "#F87171"))

        val sStr = String.format(Locale.US, "%.1f", sized.positionSizeUsdt)
        val rkStr = String.format(Locale.US, "%.2f", sized.riskUsdt)
        val totalQty = sized.positionQty.coerceAtLeast(0.0)
        fun fmtQ(q: Double): String = when {
            q >= 1000.0 -> String.format(Locale.US, "%.1f", q)
            q >= 10.0 -> String.format(Locale.US, "%.2f", q)
            q >= 1.0 -> String.format(Locale.US, "%.3f", q)
            else -> String.format(Locale.US, "%.4f", q)
        }
        marginRow?.visibility = if (sized.marginUsdt > 0.0) View.VISIBLE else View.GONE
        marginRow?.text = "💰 Маржа: $${String.format(Locale.US, "%.2f", sized.marginUsdt)}  📋"
        riskRow?.text = "⚖️ ${sized.aiLeverage}x | Позиція $$sStr | ${fmtQ(totalQty)} шт | SL -$$rkStr 📋"
        entryRow?.text = "${if (sized.marketEntry) "⚡ РИНОК (${ExchangeConfig.takerFeeLabel(sized.exchange, sized.symbol)})" else "💰 ЛІМІТКА (0%)"}: ${fmtPrice(sized.makerEntryPrice)}  📋"
        tp1Row?.visibility = View.GONE
        tp2Row?.visibility = View.GONE
        val showPyr1Btn = sized.userEntered && sized.pyramid1AlertSent && !sized.pyramidTriggered
        val showPyr2Btn = sized.userEntered && sized.pyramidTriggered && sized.pyramid2AlertSent && !sized.pyramid2Triggered
        if (showPyr1Btn) {
            partialTpBtn?.visibility = View.VISIBLE
            partialTpBtn?.text = "🔥 Підтвердити Пір1 (+50%)"
        } else if (showPyr2Btn) {
            partialTpBtn?.visibility = View.VISIBLE
            partialTpBtn?.text = "🚀 Підтвердити Пір2 (+35%)"
        } else {
            partialTpBtn?.visibility = View.GONE
        }

        val exitTxt = if (sized.canonicalEngine() == "S1_SHORT" && sized.tpPrice > 0.0) {
            "🎯 TP 6.0R (Maker 0%): ${fmtPrice(sized.tpPrice)} • Трейл 2.6 ATR"
        } else {
            "🐢 БЕЗ TP • BE @ +2.0R • Трейл: мін. ${AppRuntime.spotBarbell.c4TrailBars}×4H"
        }
        tpRow?.text = exitTxt
        val slTag = when {
            sized.trailingSlActive -> "SL (📈 Трейл)"
            sized.slMovedToBe -> "SL (БУ)"
            else -> "SL (${sized.slReason})"
        }
        slRow?.text = "$slTag: ${fmtPrice(sized.effectiveSlPrice())}  📋"
    }

    private fun copyText(value: String, label: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Скопійовано $label: $value", Toast.LENGTH_SHORT).show()
    }

    private fun fmtPrice(p: Double): String = PriceFmt.fmt(p)

    override fun onDestroy() {
        super.onDestroy()
        AppRuntime.listeners.remove(stateListener)
        mainHandler.removeCallbacks(periodicRefresh)
        rootView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootView = null
    }

    companion object {
        const val ACTION_CLOSE = "com.mexcai.trader.CLOSE_OVERLAY"
        const val EXTRA_SIGNAL_ID = "signal_id"
    }
}
