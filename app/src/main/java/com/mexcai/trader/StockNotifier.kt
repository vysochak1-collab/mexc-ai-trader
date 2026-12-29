package com.mexcai.trader

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Texts of the stock tab for the notification bar, Telegram and the widget. v28.20: the same order and words as in the crypto signals. */
object StockTexts {
    fun time(ms: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))
    fun date(ms: Long): String = SimpleDateFormat("dd.MM", Locale.US).format(Date(ms))
    private fun usd(v: Double): String = (if (v < 0.0) "-" else "+") + PriceFmt.usd(abs(v))
    fun dir(side: Int): String = if (side > 0) "LONG" else "SHORT"
    fun dirMark(side: Int): String = if (side > 0) "🟢 LONG" else "🔴 SHORT"
    /** Distance of a price from the entry in percent of the entry: +6.0% for the take, -32.0% for the stop. */
    fun away(t: StockTrade, price: Double, from: Double = t.entry): String = String.format(Locale.US, "%+.1f%%", t.side * (price / from - 1.0) * 100.0)
    fun qty(t: StockTrade): String {
        val n = String.format(Locale.US, if (t.shares >= 100.0) "%.0f" else if (t.shares >= 1.0) "%.2f" else "%.3f", t.shares)
        return "$n акц." + if (t.lots > 0L) " (${t.lots} конт.)" else ""
    }
    private fun riskPct(t: StockTrade): String = String.format(Locale.US, "%.2f%%", t.sizePart * abs(t.stop / t.entry - 1.0) * 100.0)

    fun signalTitle(t: StockTrade): String = "⚡ ${t.ticker} ${dir(t.side)} ${t.leverage}x • АКЦІЇ (${riskPct(t)})"

    /** The first line is all that a folded notification shows, so it says how much money to put. */
    fun signalText(t: StockTrade): String {
        val p = { v: Double -> StockFmt.px(v, t.scale) }
        return "💰 Маржа ${PriceFmt.usd(t.marginUsd)} × ${t.leverage} = позиція ${PriceFmt.usd(t.sizeUsd)}\n" +
            "🎯 Вхід зараз ≈ ${p(t.entry)} • SL ${p(t.stop)} • TP ${p(t.take)}\n" +
            "Ризик ${PriceFmt.usd(t.riskUsd)} • Вхід ${if (t.side > 0) "не дорожче" else "не дешевше"} ${p(t.validTo)}, до ${time(t.validUntil)}\n" +
            "Вихід: TP або порада програми перед закриттям біржі" +
            (if (t.tooSmall) "\n⚠️ Позиція менша за мінімальний ордер цього контракту" else "") +
            (if (t.report.isNotBlank()) "\n📅 Наступний звіт: ${t.report}" else "") +
            (t.news.firstOrNull()?.let { "\n📰 ${it.title}" } ?: "")
    }

    fun signalHtml(t: StockTrade): String {
        val p = { v: Double -> "<code>${StockFmt.px(v, t.scale)}</code>" }
        val fee = String.format(Locale.US, "%.2f%%", t.fee * 100.0)
        return "<b>⚡ АКЦІЇ MEXC v${BuildConfig.VERSION_NAME}: ${t.ticker} ${dirMark(t.side)} (${t.leverage}x)</b>\n" +
            "🏢 ${esc(t.name).ifBlank { t.ticker }} | Контракт: <code>${t.symbol}</code>\n" +
            "⚖️ <b>1. Плече та сума:</b>\n" +
            "   • Плече: <b>${t.leverage}x</b> | Маржа: <code>${PriceFmt.usd(t.marginUsd)}</code> | Позиція: <code>${PriceFmt.usd(t.sizeUsd)}</code>\n" +
            "   • К-сть: <code>${qty(t)}</code> | Ризик (SL): <b>-${PriceFmt.usd(t.riskUsd)}</b> (${riskPct(t)})\n" +
            "🚪 <b>2. Вхід:</b> <b>⚡ РИНКОВИЙ ОРДЕР ($fee) ЗАРАЗ</b> ≈ ${p(t.entry)}, ${if (t.side > 0) "не дорожче" else "не дешевше"} ${p(t.validTo)}, до ${time(t.validUntil)}\n" +
            "🛑 <b>3. Stop-Loss (Stop-Market):</b> ${p(t.stop)} (${away(t, t.stop)})\n" +
            "🎯 <b>4. Тейк і вихід:</b> лімітка <b>TP</b> на ${p(t.take)} (${away(t, t.take)}). Якщо не спрацює, з наступної сесії щовечора скажу, тримати чи закривати" +
            (if (t.tooSmall) "\n⚠️ <i>Позиція менша за мінімальний ордер цього контракту: збільш депозит або розмір</i>" else "") +
            (if (t.report.isNotBlank()) "\n📅 Наступний звіт: ${t.report}" else "") +
            t.news.joinToString("") { "\n📰 <a href=\"${esc(it.url).replace("\"", "%22")}\">${esc(it.title)}</a> (${esc(it.source)})" }
    }

    fun enteredHtml(t: StockTrade): String {
        val p = { v: Double -> "<code>${StockFmt.px(v, t.scale)}</code>" }
        return "<b>✅ АКЦІЇ, ВХІД ЗАПИСАНО: ${t.ticker} ${dirMark(t.side)}</b>\n" +
            "💵 Ціна входу: ${p(t.ownEntry)} (сигнал був ${p(t.entry)}, ${gap(t.entryGapPct)})\n" +
            "Постав на біржі зараз:\n🛑 SL (Stop-Market): ${p(t.ownStop)} (${usd(t.ownUsd(t.ownStop))})\n🎯 TP (лімітка): ${p(t.ownTake)} (${usd(t.ownUsd(t.ownTake))})\n" +
            "Далі веду позицію сам: щовечора скажу, тримати чи закривати."
    }

    /** The user's price against the price of the signal. */
    fun gap(v: Double): String = when {
        abs(v) < 0.005 -> "та сама ціна"
        else -> String.format(Locale.US, if (v > 0.0) "краще на %.2f%%" else "гірше на %.2f%%", abs(v))
    }

    // ---- the notification that stays in the shade while a position is open

    fun liveTitle(x: StockLive): String =
        "${if (x.trade.ownUsd(x.price) >= 0.0) "🟢" else "🔴"} ${x.trade.ticker} ${dir(x.trade.side)} ${x.trade.leverage}x: ${pct2(x.trade.ownPct(x.price))} (${usd(x.trade.ownUsd(x.price))})"

    fun liveText(x: StockLive): String {
        val t = x.trade
        val p = { v: Double -> StockFmt.px(v, t.scale) }
        return "Зараз ${p(x.price)} • SL ${p(t.ownStop)} • TP ${p(t.ownTake)}\n${x.guide.title}" + (if (x.guide.evening.isNotBlank()) "\n${x.guide.evening}" else "")
    }

    fun holdTitle(x: StockLive, known: Boolean = true): String =
        "🌙 ${x.trade.ticker}: ${if (known) "тримаємо далі" else "вечірньої поради немає"}, ${pct2(x.trade.ownPct(x.price))} (${usd(x.trade.ownUsd(x.price))})"
    fun holdText(x: StockLive, known: Boolean = true): String {
        val t = x.trade
        val p = { v: Double -> StockFmt.px(v, t.scale) }
        if (!known) return "Yahoo Finance сьогодні не віддала денних цін, тому вечірній рівень не пораховано, і програма не може сказати, чи закривати. SL ${p(t.ownStop)} і TP ${p(t.ownTake)} лишаються на біржі."
        return "Ціна ${p(x.price)} ${if (t.side > 0) "не вища" else "не нижча"} за вечірній рівень ${p(t.exitLevel)}, тому не закриваємо. SL ${p(t.ownStop)} і TP ${p(t.ownTake)} лишаються на біржі. За 5 хвилин до закриття перевірю ще раз."
    }

    fun nearStopTitle(x: StockLive): String = "⚠️ ${x.trade.ticker} близько до стопа: ${pct2(x.trade.ownPct(x.price))} (${usd(x.trade.ownUsd(x.price))})"
    fun nearStopText(x: StockLive): String {
        val t = x.trade
        return "Зараз ${StockFmt.px(x.price, t.scale)}, SL ${StockFmt.px(t.ownStop, t.scale)}. Перевір, що Stop-Market стоїть на біржі. За правилами позицію тримаємо, стоп не рухаємо."
    }

    /** The change of the price itself: for a short a rise is the loss. */
    fun jumpTitle(t: StockTrade, price: Double): String =
        "🚨 ${t.ticker} ${dir(t.side)}: ціна ${if (price > t.ownEntry) "зросла" else "впала"} на ${String.format(Locale.US, "%.0f%%", abs(price / t.ownEntry - 1.0) * 100.0)} від входу"
    fun jumpText(t: StockTrade, price: Double): String =
        "Зараз ${StockFmt.px(price, t.scale)}, вхід ${StockFmt.px(t.ownEntry, t.scale)}, SL ${StockFmt.px(t.ownStop, t.scale)}. Відкрий MEXC і перевір позицію: спрацював стоп чи акцію поділили (спліт). " +
            "Сама програма розрізнить це, лише коли відкриється біржа США й оновиться історія цін."

    fun reportTitle(t: StockTrade): String = "📰 ${t.ticker}: звіт до наступної сесії"
    fun reportText(t: StockTrade): String =
        "Квартальний звіт ${t.report}. Після нього ціна може різко стрибнути. За правилами позиція лишається: на історії закривати перед звітом " +
            "було не вигідніше. Перевір, що на біржі стоїть SL ${StockFmt.px(t.ownStop, t.scale)}."

    fun closeTitle(t: StockTrade, closeMs: Long, reminder: Boolean): String =
        "🔔 ${t.ticker}: ЗАКРИЙ ПО РИНКУ до ${time(closeMs)}" + if (reminder) " (нагадую)" else ""

    fun closeText(t: StockTrade, price: Double, day: Int): String {
        val why = if (t.exitDay == day && StockEngine.endsTonight(t.side, price, t.exitLevel)) {
            "Ціна ${StockFmt.px(price, t.scale)} ${if (t.side > 0) "вища" else "нижча"} за вечірній рівень ${StockFmt.px(t.exitLevel, t.scale)}."
        } else "Минуло ${StockEngine.MAX_SESSIONS} сесій."
        return "Зараз ${pct2(t.ownPct(price))} (${usd(t.ownUsd(price))}). $why За правилами угода закінчується сьогодні. Після закриття зніми SL і TP та натисни «Вийшов»."
    }

    fun closedTitle(t: StockTrade): String =
        if (t.ownWhy == StockEngine.WHY_SPLIT) "⚠️ ${t.ticker}: спліт акції"
        else (if (t.ownPct() > 0.0) "🏆 " else "❌ ") + "${t.ticker}: ${if (t.ownWhy == StockEngine.WHY_TAKE) "тейк-профіт" else t.ownWhy} ${StockFmt.px(t.ownExit, t.scale)}"

    fun closedText(t: StockTrade): String =
        if (t.ownWhy == StockEngine.WHY_SPLIT) "Ціна й кількість акцій змінилися, тому програма більше не стежить за цією угодою. Перевір позицію на MEXC і закрий її вручну."
        else "Результат ${pct2(t.ownPct())} (${usd(t.ownUsd())}). Перевір, що біржа закрила позицію, і зніми другий ордер."

    fun openTitle(openMs: Long): String = "🕟 Акції: біржа США відкриється о ${time(openMs)}"

    /** [plan] holds only the levels that are waited for. The stop and the take of each are given, but it is said that they are not signals yet. */
    fun openText(plan: StockPlan, own: List<StockLive>, closeMs: Long, html: Boolean = false): String {
        val c = { v: String -> if (html) "<code>$v</code>" else v }
        val b = { v: String -> if (html) "<b>$v</b>" else v }
        val lines = ArrayList<String>()
        for (x in own) lines.add("👤 ${b("${x.trade.ticker} ${dir(x.trade.side)}")}: ${pct2(x.trade.ownPct(x.price))} • SL ${c(StockFmt.px(x.trade.ownStop, x.trade.scale))} • TP ${c(StockFmt.px(x.trade.ownTake, x.trade.scale))}" + (if (x.guide.evening.isNotBlank()) "\n   ${x.guide.evening}" else ""))
        val lv = plan.levels
        if (lv.isNotEmpty()) {
            lines.add("Чекаю рівнів: ${lv.size}. Це ще не сигнали, заходь лише після «⚡».")
            for (l in lv.take(8)) lines.add("🎯 ${b("${l.ticker} ${dir(l.side)}")} ${c(StockFmt.px(l.level, l.scale))} • SL ${c(StockFmt.px(StockEngine.stop(l.side, l.level, l.atr), l.scale))} • TP ${c(StockFmt.px(StockEngine.take(l.side, l.level, l.atr), l.scale))}")
            if (lv.size > 8) lines.add("і ще ${lv.size - 8} у вкладці «Акції»")
        }
        lines.add("Сесія до ${time(closeMs)}.")
        return lines.joinToString("\n")
    }

    fun pct2(v: Double): String = String.format(Locale.US, "%+.2f%%", v)
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

class StockNotifier(private val context: Context) : StockOut {

    private val manager: NotificationManager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun builder(tag: String, title: String, text: String, channel: String): NotificationCompat.Builder {
        val pi = PendingIntent.getActivity(
            context, tag.hashCode(), Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, "stocks"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, channel)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(if (channel == MonitorService.CH_SIGNALS) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pi)
    }

    private fun push(tag: String, title: String, text: String, channel: String, until: Long = 0L) {
        try {
            val b = builder(tag, title, text, channel)
            if (until > 0L) b.setTimeoutAfter((until - System.currentTimeMillis()).coerceAtLeast(300_000L))
            manager.notify(tag.hashCode(), b.build())
        } catch (_: Exception) {
        }
    }

    private fun drop(vararg tags: String) {
        try { tags.forEach { manager.cancel(it.hashCode()) } } catch (_: Exception) {}
    }

    private fun telegram(html: String) {
        AppRuntime.ioExecutor.execute { AppRuntime.telegram.sendHtml(AppRuntime.prefs.load(), html) }
    }

    override fun signal(t: StockTrade) {
        // As with the crypto signals: the widget turns to the new one, and the notification goes away when the time for the entry is over
        AppRuntime.selectedOverlaySignalId = t.id
        push("stock_${t.id}", StockTexts.signalTitle(t), StockTexts.signalText(t), MonitorService.CH_SIGNALS, t.validUntil)
        telegram(StockTexts.signalHtml(t))
    }

    override fun entered(t: StockTrade) {
        drop("stock_${t.id}")
        telegram(StockTexts.enteredHtml(t))
    }

    override fun closeTonight(t: StockTrade, price: Double, closeMs: Long, reminder: Boolean) {
        drop("stock_hold_${t.id}")
        val title = StockTexts.closeTitle(t, closeMs, reminder)
        val text = StockTexts.closeText(t, price, UsSession.toInt(UsSession.dateOf(closeMs)))
        push("stock_close_${t.id}", title, text, MonitorService.CH_SIGNALS)
        telegram("<b>$title</b>\n$text")
    }

    override fun holdTonight(x: StockLive, known: Boolean) {
        push("stock_hold_${x.trade.id}", StockTexts.holdTitle(x, known), StockTexts.holdText(x, known), MonitorService.CH_SIGNALS_STD)
        telegram("<b>${StockTexts.holdTitle(x, known)}</b>\n${StockTexts.holdText(x, known)}")
    }

    override fun nearStop(x: StockLive) {
        push("stock_near_${x.trade.id}", StockTexts.nearStopTitle(x), StockTexts.nearStopText(x), MonitorService.CH_SIGNALS)
        telegram("<b>${StockTexts.nearStopTitle(x)}</b>\n${StockTexts.nearStopText(x)}")
    }

    override fun bigMove(t: StockTrade, price: Double) {
        push("stock_jump_${t.id}", StockTexts.jumpTitle(t, price), StockTexts.jumpText(t, price), MonitorService.CH_SIGNALS)
        telegram("<b>${StockTexts.jumpTitle(t, price)}</b>\n${StockTexts.jumpText(t, price)}")
    }

    override fun ownClosed(t: StockTrade) {
        push("stock_done_${t.id}", StockTexts.closedTitle(t), StockTexts.closedText(t), MonitorService.CH_SIGNALS)
        telegram("<b>${StockTexts.closedTitle(t)}</b>\n${StockTexts.closedText(t)}")
    }

    override fun reportAhead(t: StockTrade) {
        push("stock_report_${t.id}", StockTexts.reportTitle(t), StockTexts.reportText(t), MonitorService.CH_SIGNALS_STD)
        telegram("<b>${StockTexts.reportTitle(t)}</b>\n${StockTexts.reportText(t)}")
    }

    override fun moneyMoved(text: String) {
        push("stock_money", "💰 Реінвест акцій", text, MonitorService.CH_SIGNALS_STD)
        telegram("<b>$text</b>")
    }

    override fun beforeOpen(plan: StockPlan, own: List<StockLive>, openMs: Long, closeMs: Long) {
        push("stock_open", StockTexts.openTitle(openMs), StockTexts.openText(plan, own, closeMs), MonitorService.CH_SIGNALS_STD, closeMs)
        telegram("<b>${StockTexts.openTitle(openMs)}</b>\n${StockTexts.openText(plan, own, closeMs, html = true)}")
    }

    /** What the lines in the shade say now: trade id to the time and the state of the last update. */
    private val shown = HashMap<String, Pair<Long, String>>()

    /**
     * v28.20: one silent line in the shade for every open position of the user: the result, the stop, the take and what to do.
     * It is renewed about once a minute, or at once when the advice changes, and goes away with the position. Without the running
     * scanner there is no such line: nobody would renew it.
     */
    @Synchronized
    override fun live(list: List<StockLive>) {
        if (list.isNotEmpty() && !AppRuntime.scannerRunning.get()) return live(emptyList())
        try {
            val nm = manager
            val present = nm.activeNotifications.filter { it.tag == LIVE_TAG }.mapTo(HashSet()) { it.id }
            val ids = list.mapTo(HashSet()) { it.trade.id.hashCode() }
            present.filter { it !in ids }.forEach { nm.cancel(LIVE_TAG, it) }
            shown.keys.retainAll(list.mapTo(HashSet()) { it.trade.id })
            val now = System.currentTimeMillis()
            for (x in list) {
                val id = x.trade.id.hashCode()
                val state = "${x.guide.code}|${x.guide.held}|${x.trade.exitDay}"
                val last = shown[x.trade.id]
                val same = last != null && last.second == state
                // Swiped away by the user (possible since Android 14): it comes back only when there is something new to do
                if (same && id !in present || same && now - last!!.first < LIVE_EVERY_MS || x.price <= 0.0) continue
                val b = builder("stock_live_${x.trade.id}", StockTexts.liveTitle(x), StockTexts.liveText(x), MonitorService.CH_STOCK_LIVE)
                    .setPriority(NotificationCompat.PRIORITY_LOW).setAutoCancel(false).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                nm.notify(LIVE_TAG, id, b.build())
                shown[x.trade.id] = Pair(now, state)
            }
        } catch (_: Exception) {
        }
    }

    override fun changed() = AppRuntime.notifyListenersThrottled(700L)

    private companion object {
        const val LIVE_TAG = "stock_live"
        const val LIVE_EVERY_MS = 55_000L
    }
}
