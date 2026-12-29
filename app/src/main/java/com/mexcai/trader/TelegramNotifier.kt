package com.mexcai.trader

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class TelegramNotifier {

    private val pending = PendingMessages()

    /** Called every minute while the scanner runs: delivers what failed because of the network. */
    fun flushPending(settings: AppSettings) {
        if (pending.size() == 0 || !settings.telegramEnabled) return
        AppRuntime.ioExecutor.execute {
            pending.flush(System.currentTimeMillis()) { sendOnce(settings, it).first in 200..299 }
        }
    }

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
        if (cleanToken(settings.telegramBotToken).isBlank() || cleanChatId(settings.telegramChatId).isBlank()) {
            return Pair(false, "Заповніть Telegram Bot Token та Chat ID")
        }
        val (code, resp) = sendOnce(settings, htmlMessage)
        // No network, Telegram overloaded or rate limit: the message is kept and sent again (not the "Test" button)
        if (!force && (code == -1 || code == 429 || code >= 500)) pending.add(htmlMessage, System.currentTimeMillis())
        return if (code in 200..299) {
            Pair(true, "OK")
        } else {
            Pair(false, formatTelegramError(code, resp))
        }
    }

    private fun sendOnce(settings: AppSettings, htmlMessage: String): Pair<Int, String> {
        val token = cleanToken(settings.telegramBotToken)
        val chatId = cleanChatId(settings.telegramChatId)
        if (token.isBlank() || chatId.isBlank()) return Pair(0, "")
        val first = executeSend(token, chatId, htmlMessage, useHtml = true)
        return if (first.first == 400 && first.second.contains("parse entities", ignoreCase = true)) {
            executeSend(token, chatId, stripHtmlTags(htmlMessage), useHtml = false)
        } else first
    }

    fun sendHtml(settings: AppSettings, htmlMessage: String, force: Boolean = false): Boolean =
        sendHtmlDetailed(settings, htmlMessage, force).first

    fun sendNewSignal(settings: AppSettings, s: SignalRecord) {
        val dirEmoji = if (s.direction == "LONG") "🟢 LONG" else "🔴 SHORT"
        val exName = ExchangeConfig.displayName(settings.exchange)
        val msg = buildString {
            append("<b>⚡ ${exName.uppercase(Locale.US)} v${BuildConfig.VERSION_NAME} PRO-3: ${s.symbol} $dirEmoji (${s.aiLeverage}x)</b>\n")
            append("🎯 Двигун: <code>${s.canonicalEngine()}</code> | ⭐ <b>${s.riskGrade}</b> | 🕒 <b>${s.session}</b>\n")
            val qtyFmt = when {
                s.positionQty >= 1000.0 -> fmt(s.positionQty, 1)
                s.positionQty >= 10.0 -> fmt(s.positionQty, 2)
                s.positionQty >= 1.0 -> fmt(s.positionQty, 3)
                else -> fmt(s.positionQty, 4)
            }
            append("🤖 Автопілот: <b>${s.marketRegime}</b> | У роботі: <b>$${fmt(settings.depositUsdt, 0)}</b> (Сейф: $${fmt(settings.vaultUsdt, 0)})\n")
            append("⚖️ <b>1. Плече та Сума (від депозиту):</b>\n")
            append("   • Плече: <b>${s.aiLeverage}x</b> | Маржа: <code>$${fmt(s.marginUsdt, 2)}</code> | Позиція: <code>$${fmt(s.positionSizeUsdt, 2)}</code>\n")
            append("   • К-сть монет: <code>$qtyFmt</code> | Ризик (SL): <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}% • ${s.aiRiskReason})\n")
            append("🚪 <b>2. Вхід:</b> <b>⚡ РИНКОВИЙ ОРДЕР (${ExchangeConfig.takerFeeLabel(s.exchange, s.symbol)} Taker) ЗАРАЗ</b> ≈ <code>${fmtPrice(s.makerEntryPrice)}</code>\n")
            val slWhy = if (s.trailingSlActive) "${s.trailingSlReason}; розмір позиції пораховано від ${fmtPrice(s.slPrice)}" else s.slReason
            append("🛑 <b>3. Stop-Loss (Stop-Market):</b> <code>${fmtPrice(s.effectiveSlPrice())}</code> ($slWhy) | Лікв: ~${fmtPrice(s.estLiqPrice)}\n")
            if (s.canonicalEngine() == "S1_SHORT" && s.tpPrice > 0.0) {
                append("🎯 <b>4. Тейк і Вихід:</b> лімітка <b>TP 6.0R (Maker 0%)</b> на <code>${fmtPrice(s.tpPrice)}</code> + трейлінг <b>2.6 ATR1H</b> (до 10д)\n")
            } else {
                append("🐢 <b>4. Тейк і Вихід:</b> <b>БЕЗ ФІКС. TP</b> — авто-БУ (+0.1%) на +2.0R + трейл <b>${AiBrainEngine.c4TrailText(AppRuntime.spotBarbell.c4TrailBars)}</b> (до ${s.maxHoldHours / 24}д)\n")
            }
            if (s.canonicalEngine() == "S1_SHORT" && s.marketRegime == "TURTLE_C4") {
                append("📉 <i>Слабка монета: нижче своєї EMA50 на дні й за 30 днів гірша за BTC. Тому шорт дозволено й при BTC вище EMA50.</i>\n")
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
            if (s.marginUsdt > 0.0) append("💰 Маржа: <code>$${fmt(s.marginUsdt, 2)}</code> × ${s.aiLeverage}x = позиція <code>$${fmt(s.positionSizeUsdt, 2)}</code>\n")
            append("🛑 SL: <code>${fmtPrice(s.effectiveSlPrice())}</code> | Ризик: <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}%)")
        }
        sendHtml(settings, msg)
    }

    /** [closeByHand]: the holding time is over and nothing on the exchange closes the position by itself. */
    fun sendOutcome(settings: AppSettings, s: SignalRecord, wrPct: Double, engState: EngineRiskState, closeByHand: Boolean = false) {
        val resEmoji = if (s.status == "WIN" || s.pnlR > 0) "🏆 WIN" else "❌ LOSS"
        val userTag = if (s.userEntered) " [МОЯ УГОДА]" else " [АВТО-АНАЛІЗ]"
        val uSign = if (s.pnlUsdt >= 0.0) "+" else "-"
        val guardNote = if (engState.guard3SlActive && settings.engine3SlGuardEnabled) {
            "\n🛡 <b>3-SL Guard АКТИВОВАНО (${engState.engine}):</b> ${engState.consecLosses} стопи підряд → наступний ризик ×0.50 до першого WIN!"
        } else {
            "\n🛡 ${engState.engine}: серія стопів ${engState.consecLosses}/3 • PF ${fmt(engState.pf, 2)}"
        }
        val msg = buildString {
            if (closeByHand) append("<b>⏳ ЗАКРИЙТЕ ПОЗИЦІЮ ЗАРАЗ ПО РИНКУ: ${s.symbol}</b>\nТермін утримання (${s.maxHoldHours / 24} діб) вичерпано.\n\n")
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
    private fun fmtPrice(p: Double): String = PriceFmt.fmt(p)
}
