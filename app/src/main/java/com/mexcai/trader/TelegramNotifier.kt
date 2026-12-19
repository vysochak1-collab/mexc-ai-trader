package com.mexcai.trader

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class TelegramNotifier {

    private fun cleanToken(raw: String): String {
        val t = raw.filterNot { it.isWhitespace() }
        return if (t.startsWith("bot", ignoreCase = true) && t.length > 10 && t[3].isDigit()) {
            t.substring(3)
        } else {
            t
        }
    }

    private fun cleanChatId(raw: String): String = raw.filterNot { it.isWhitespace() }

    private fun stripHtmlTags(html: String): String = html
        .replace(Regex("<[^>]*>"), "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun executeSend(token: String, chatId: String, message: String, useHtml: Boolean): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.telegram.org/bot$token/sendMessage")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 9000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            val body = JSONObject().apply {
                put("chat_id", chatId)
                put("text", message)
                if (useHtml) put("parse_mode", "HTML")
                put("disable_web_page_preview", true)
            }.toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            Pair(code, resp)
        } catch (e: Exception) {
            Pair(-1, e.message ?: "Помилка мережі")
        } finally {
            conn?.disconnect()
        }
    }

    private fun formatTelegramError(code: Int, rawResp: String): String {
        if (code == -1) return "Немає зв'язку з api.telegram.org ($rawResp)"
        val desc = try {
            JSONObject(rawResp).optString("description", rawResp)
        } catch (_: Exception) {
            rawResp
        }
        val low = desc.lowercase(Locale.US)
        return when {
            code == 401 || low.contains("unauthorized") -> "401: Невірний Bot Token (перевірте токен від @BotFather)"
            low.contains("chat not found") -> "400: Чат не знайдено — відкрийте свого бота в Telegram і натисніть /start!"
            low.contains("bot was blocked") -> "403: Ви заблокували бота — розблокуйте його в Telegram"
            low.contains("not found") -> "404: Помилка у токені бота (зайві символи або пробіли)"
            else -> "HTTP $code: $desc"
        }
    }

    fun sendHtmlDetailed(settings: AppSettings, htmlMessage: String, force: Boolean = false): Pair<Boolean, String> {
        if (!force && !settings.telegramEnabled) {
            return Pair(false, "Перемикач Telegram вимкнений у налаштуваннях")
        }
        val token = cleanToken(settings.telegramBotToken)
        val chatId = cleanChatId(settings.telegramChatId)
        if (token.isBlank() || chatId.isBlank()) {
            return Pair(false, "Заповніть Telegram Bot Token та Chat ID")
        }
        var (code, resp) = executeSend(token, chatId, htmlMessage, useHtml = true)
        if (code == 400 && resp.contains("parse entities", ignoreCase = true)) {
            val plain = stripHtmlTags(htmlMessage)
            val retry = executeSend(token, chatId, plain, useHtml = false)
            code = retry.first
            resp = retry.second
        }
        return if (code in 200..299) {
            Pair(true, "OK")
        } else {
            Pair(false, formatTelegramError(code, resp))
        }
    }

    fun sendHtml(settings: AppSettings, htmlMessage: String, force: Boolean = false): Boolean =
        sendHtmlDetailed(settings, htmlMessage, force).first

    fun sendNewSignal(settings: AppSettings, s: SignalRecord) {
        val dirEmoji = if (s.direction == "LONG") "🟢 LONG" else "🔴 SHORT"
        val exName = ExchangeConfig.displayName(settings.exchange)
        val msg = buildString {
            append("<b>⚡ ${exName.uppercase(Locale.US)} v28.7 S1+Q2 PRO: ${s.symbol} $dirEmoji (${s.aiLeverage}x)</b>\n")
            append("🎯 Двигун: <code>${s.canonicalEngine()}</code> | ⭐ <b>${s.riskGrade}</b> | 🕒 <b>${s.session}</b>\n")
            val qtyFmt = when {
                s.positionQty >= 1000.0 -> fmt(s.positionQty, 1)
                s.positionQty >= 10.0 -> fmt(s.positionQty, 2)
                s.positionQty >= 1.0 -> fmt(s.positionQty, 3)
                else -> fmt(s.positionQty, 4)
            }
            val slDist = kotlin.math.abs(s.makerEntryPrice - s.slPrice).coerceAtLeast(s.makerEntryPrice * 0.005)
            val isL = s.direction == "LONG"
            val pyr1Px = if (isL) s.makerEntryPrice + slDist * 1.80 else (s.makerEntryPrice - slDist * 1.80).coerceAtLeast(0.0)
            val pyr2Px = if (isL) s.makerEntryPrice + slDist * 3.50 else (s.makerEntryPrice - slDist * 3.50).coerceAtLeast(0.0)

            append("🧭 Стан ринку M3: <b>${s.marketRegime}</b> | Депо в роботі: <b>$${fmt(settings.depositUsdt, 0)}</b> (Сейф: $${fmt(settings.vaultUsdt, 0)})\n")
            append("⚖️ <b>1. Плече та Сума (від депозиту):</b>\n")
            append("   • Плече: <b>${s.aiLeverage}x</b> | Маржа: <code>$${fmt(s.marginUsdt, 2)}</code> | Позиція: <code>$${fmt(s.positionSizeUsdt, 2)}</code>\n")
            append("   • К-сть монет: <code>$qtyFmt</code> | Ризик (SL): <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}% • ${s.aiRiskReason})\n")
            append("🚪 <b>2. Як заходити:</b>\n")
            if (s.marketEntry) {
                append("   • <b>⚡ РИНКОВИЙ ОРДЕР (Market, 0.02% Taker) ЗАРАЗ</b> ≈ <code>${fmtPrice(s.makerEntryPrice)}</code>\n")
            } else {
                append("   • <b>💰 ЛІМІТНИЙ ОРДЕР (Maker 0%)</b> по <code>${fmtPrice(s.makerEntryPrice)}</code> (TTL 60 хв)\n")
            }
            append("🛑 <b>3. Stop-Loss (Stop-Market):</b> <code>${fmtPrice(s.slPrice)}</code> (${s.slReason}) | Лікв: ~${fmtPrice(s.estLiqPrice)}\n")
            append("📈 <b>4. Тейк і Вихід:</b> <b>БЕЗ ФІКС. TP</b> — вільний трейлінг-стоп <b>2.6 ATR</b> (до ${s.maxHoldHours}h)\n")
            if (settings.pyramidEnabled && s.isPyramidEligible()) {
                append("🔥 <b>Піраміда 1 (+50%):</b> на <code>${fmtPrice(pyr1Px)}</code> (+1.8R, коли SL у БУ)\n")
                append("🚀 <b>Піраміда 2 (+35%):</b> на <code>${fmtPrice(pyr2Px)}</code> (+3.5R, коли трейл ≥+1R)\n")
            }
            if (s.canonicalEngine() == "Q2_LONG_BO") {
                append("⏳ <b>Тайм-стоп 24h:</b> якщо через 24 год ≤ +0.1R — закривай по ринку!\n")
            }
            if (s.belowMinNotional) {
                append("⚠️ <i>Позиція &lt;$5 (мін. ліміт $exName) — збільште депозит або ризик%</i>\n")
            }
            append("💸 Fund: ${fmt(s.fundingBps, 2)}bp | OI Δ: <b>${fmt(s.oiDeltaPct, 1)}%</b> | Спред: ${fmt(s.spreadPct, 2)}%")
        }
        sendHtml(settings, msg)
    }

    fun sendTradeEntered(settings: AppSettings, s: SignalRecord) {
        val msg = buildString {
            append("<b>✅ ПІДТВЕРДЖЕНО ВХІД: ${s.symbol} (${s.direction})</b>\n")
            append("🎯 Двигун: <code>${s.canonicalEngine()}</code> | 🕒 ${s.session}\n")
            append("💵 Ціна входу: <code>${fmtPrice(s.userEntryPrice)}</code>\n")
            append("🛑 SL: <code>${fmtPrice(s.slPrice)}</code> | Ризик: <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}%)")
        }
        sendHtml(settings, msg)
    }

    fun sendOutcome(settings: AppSettings, s: SignalRecord, wrPct: Double, engState: EngineRiskState) {
        val resEmoji = if (s.status == "WIN" || s.pnlR > 0) "🏆 WIN" else "❌ LOSS"
        val userTag = if (s.userEntered) " [МОЯ УГОДА]" else " [АВТО-АНАЛІЗ]"
        val uSign = if (s.pnlUsdt >= 0.0) "+" else "-"
        val guardNote = if (engState.guard3SlActive && settings.engine3SlGuardEnabled) {
            "\n🛡 <b>3-SL Guard АКТИВОВАНО (${engState.engine}):</b> ${engState.consecLosses} стопи підряд → наступний ризик ×0.50 до першого WIN!"
        } else {
            "\n🛡 ${engState.engine}: серія стопів ${engState.consecLosses}/3 • PF ${fmt(engState.pf, 2)}"
        }
        val msg = buildString {
            append("<b>$resEmoji$userTag: ${s.symbol} (${s.direction})</b>\n")
            append("🎯 ${s.canonicalEngine()} | 🕒 ${s.session}\n")
            append("📊 Результат: <b>${fmt(s.pnlPct, 2)}%</b> (<b>${uSign}$${fmt(kotlin.math.abs(s.pnlUsdt), 2)}</b> | ${fmt(s.pnlR, 2)}R)\n")
            append("📈 Live WR: <b>${fmt(wrPct, 1)}%</b>$guardNote")
        }
        sendHtml(settings, msg)
    }

    fun sendTradeAdvisory(settings: AppSettings, s: SignalRecord, title: String, detailsHtml: String) {
        val msg = buildString {
            append("<b>$title</b>\n")
            append("$detailsHtml\n")
            append("🎯 ${s.canonicalEngine()} | 🕒 ${s.session}")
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
