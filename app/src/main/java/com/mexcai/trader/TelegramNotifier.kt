package com.mexcai.trader

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class TelegramNotifier {

    fun sendHtml(settings: AppSettings, htmlMessage: String, force: Boolean = false): Boolean {
        if (!force && !settings.telegramEnabled) return false
        if (settings.telegramBotToken.isBlank() || settings.telegramChatId.isBlank()) return false
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.telegram.org/bot${settings.telegramBotToken}/sendMessage")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            val body = JSONObject().apply {
                put("chat_id", settings.telegramChatId)
                put("text", htmlMessage)
                put("parse_mode", "HTML")
                put("disable_web_page_preview", true)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    fun sendNewSignal(settings: AppSettings, s: SignalRecord) {
        val dirEmoji = if (s.direction == "LONG") "🟢 LONG" else "🔴 SHORT"
        val evSign = if (s.expectedEvR >= 0.0) "+" else ""
        val msg = buildString {
            val bypassTag = if (s.sniperBypass) " [🎯 SNIPER BYPASS]" else ""
            val rrLbl = if (s.targetRr >= 2.0) "🔥 SWING 1:${fmt(s.targetRr, 1).replace(".0", "")} (${s.maxHoldHours}h)" else "P_S86 (48h)"
            append("<b>⚡ MEXC AI v25.7 ULTRA-100: ${s.symbol} $dirEmoji (${s.aiLeverage}x)$bypassTag</b>\n")
            append("🧠 4-Core AI: <b>${fmt(s.aiProb * 100, 1)}%</b> | EV: <b>$evSign${fmt(s.expectedEvR, 2)}R</b> | ⭐ <b>${s.riskGrade}</b>\n")
            val regLbl = MarketRegimeSnapshot.shortBadge(s.marketRegime)
            append("🎯 Стратегія: <code>${s.strategy}</code> | 📐 <b>$rrLbl</b>\n")
            append("🌊 Режим ринку ШІ: <b>$regLbl</b> | 🕒 <b>${s.session}</b>\n")
            append("⚖️ <b>AI Ризик-Менеджмент</b> (Деп $${fmt(settings.depositUsdt, 0)}):\n")
            append("   • Плече: <b>${s.aiLeverage}x</b> | Маржа: <code>$${fmt(s.marginUsdt, 2)}</code> | Позиція: <code>$${fmt(s.positionSizeUsdt, 2)}</code>\n")
            append("   • Ризик (SL): <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}%) | Профіт (TP): <b>+$${fmt(s.estProfitUsdt, 2)}</b>\n")
            append("💰 Maker Вхід: <code>${fmtPrice(s.makerEntryPrice)}</code> (Ринк: ${fmtPrice(s.entryPrice)})\n")
            append("✅ TP: <code>${fmtPrice(s.tpPrice)}</code> → <b>${s.tpReason}</b> (1:${fmt(s.targetRr, 2)})\n")
            append("🛑 SL: <code>${fmtPrice(s.slPrice)}</code> (${s.slReason}) | ☠️ Лікв: ~${fmtPrice(s.estLiqPrice)}\n")
            if (s.tp1Price > 0.0) {
                append("💰 TP1 (+1.3R, 45%): <code>${fmtPrice(s.tp1Price)}</code>\n")
            }
            if (s.belowMinNotional) {
                append("⚠️ <i>Позиція &lt;$5 (мін. ліміт MEXC) — перевірте обсяг ордера</i>\n")
            }
            append("💸 Fund: ${fmt(s.fundingBps, 2)}bp | OI Δ: <b>${fmt(s.oiDeltaPct, 1)}%</b> | Спред: ${fmt(s.spreadPct, 2)}%\n")
            append("🔗 BTC r_max=<b>${fmt(s.effectiveBtcCorr(), 2)}</b> (72h:${fmt(s.btcCorr72, 2)}) | β-=<b>${fmt(s.btcBetaDown, 2)}</b> | RS24: ${fmt(s.rs24Pct, 1)}%\n")
            append("⏳ TTL лімітки: 15 хв (Strict Maker)")
        }
        sendHtml(settings, msg)
    }

    fun sendTradeEntered(settings: AppSettings, s: SignalRecord) {
        val msg = buildString {
            append("<b>✅ ПІДТВЕРДЖЕНО ВХІД: ${s.symbol} (${s.direction})</b>\n")
            append("🎯 Стратегія: <code>${s.strategy}</code>\n")
            append("🕒 Сесія: <b>${s.session}</b>\n")
            append("💵 Ціна входу: <code>${fmtPrice(s.userEntryPrice)}</code>\n")
            append("🎯 TP: <code>${fmtPrice(s.tpPrice)}</code> | 🛑 SL: <code>${fmtPrice(s.slPrice)}</code>\n")
            append("📝 Записано в журнал навчання ШІ.")
        }
        sendHtml(settings, msg)
    }

    fun sendOutcome(settings: AppSettings, s: SignalRecord, wrPct: Double, learnedCount: Int) {
        val resEmoji = if (s.status == "WIN" || s.pnlPct > 0) "🏆 WIN" else "❌ LOSS"
        val userTag = if (s.userEntered) " [МОЯ УГОДА]" else " [АВТО-АНАЛІЗ]"
        val msg = buildString {
            append("<b>$resEmoji$userTag: ${s.symbol} (${s.direction})</b>\n")
            append("🎯 ${s.strategy} | 🕒 ${s.session}\n")
            append("📊 Результат: <b>${fmt(s.pnlPct, 2)}%</b> (${fmt(s.pnlR, 2)}R)\n")
            append("🧠 4-Core ШІ оновлено! Live WR: <b>${fmt(wrPct, 1)}%</b> | Навчено: $learnedCount")
        }
        sendHtml(settings, msg)
    }


    fun sendTradeAdvisory(settings: AppSettings, s: SignalRecord, title: String, detailsHtml: String) {
        val msg = buildString {
            append("<b>$title</b>\n")
            append("$detailsHtml\n")
            append("🎯 ${s.strategy} | 🕒 ${s.session}")
        }
        sendHtml(settings, msg)
    }

    private fun fmt(v: Double, dec: Int): String = String.format(Locale.US, "%.${dec}f", v)
    private fun fmtPrice(p: Double): String = when {
        p >= 1000.0 -> fmt(p, 2)
        p >= 1.0 -> fmt(p, 4)
        else -> fmt(p, 6)
    }
}
