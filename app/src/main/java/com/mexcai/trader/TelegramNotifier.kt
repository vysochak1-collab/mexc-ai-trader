package com.mexcai.trader

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class TelegramNotifier {

    private fun cleanToken(raw: String): String {
        val trimmed = raw.filterNot { it.isWhitespace() }
        return if (trimmed.startsWith("bot", ignoreCase = true) && trimmed.length > 10 && trimmed[3].isDigit()) {
            trimmed.substring(3)
        } else {
            trimmed
        }
    }

    private fun cleanChatId(raw: String): String = raw.filterNot { it.isWhitespace() }

    private fun stripHtmlTags(html: String): String = html
        .replace("<[^>]*>".toRegex(), "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun executeSend(token: String, chatId: String, message: String, useHtml: Boolean): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.telegram.org/bot$token/sendMessage")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("User-Agent", "MexcAiTrader/28.0")
            }
            val body = JSONObject().apply {
                put("chat_id", chatId)
                put("text", message)
                if (useHtml) put("parse_mode", "HTML")
                put("disable_web_page_preview", true)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = try {
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } catch (_: Exception) {
                ""
            }
            Pair(code, respText)
        } catch (e: Exception) {
            Pair(-1, e.javaClass.simpleName + ": " + (e.message ?: "мережева помилка"))
        } finally {
            conn?.disconnect()
        }
    }

    private fun formatTelegramError(code: Int, rawResp: String): String {
        val desc = try {
            JSONObject(rawResp).optString("description", "").trim()
        } catch (_: Exception) {
            rawResp.take(140).trim()
        }
        val low = desc.lowercase(Locale.US)
        return when {
            code == -1 -> "Немає з'єднання з api.telegram.org ($desc)"
            code == 401 || low.contains("unauthorized") -> "Невірний Bot Token (HTTP 401 — перевірте токен від @BotFather)"
            code == 404 -> "Невірний Bot Token або URL (HTTP 404)"
            low.contains("chat not found") -> "Чат не знайдено (напишіть /start вашому боту в Telegram і перевірте Chat ID)"
            low.contains("bot was blocked") -> "Бот заблокований користувачем — розблокуйте бота в Telegram"
            low.contains("can't initiate conversation") -> "Бот не може писати першим — відкрийте бота і натисніть Start"
            low.contains("group chat was upgraded") -> "Групу оновлено до супергрупи — оновіть Chat ID (-100...)"
            desc.isNotBlank() -> "Telegram HTTP $code: $desc"
            else -> "Telegram HTTP $code"
        }
    }

    fun sendHtmlDetailed(settings: AppSettings, htmlMessage: String, force: Boolean = false): Pair<Boolean, String> {
        if (!force && !settings.telegramEnabled) return Pair(false, "Telegram вимкнено в налаштуваннях")
        val token = cleanToken(settings.telegramBotToken)
        val chatId = cleanChatId(settings.telegramChatId)
        if (token.isBlank()) return Pair(false, "Порожній Bot Token")
        if (!token.contains(":")) return Pair(false, "Некоректний формат Bot Token (має містити ':')")
        if (chatId.isBlank()) return Pair(false, "Порожній Chat ID")

        val (code1, resp1) = executeSend(token, chatId, htmlMessage, useHtml = true)
        if (code1 in 200..299) {
            return Pair(true, "✅ Повідомлення надіслано в Telegram!")
        }
        // Fallback: if Telegram rejected HTML entities (e.g. raw '<' or '&'), retry as clean plain text
        if (code1 == 400 && resp1.lowercase(Locale.US).contains("parse")) {
            val (code2, resp2) = executeSend(token, chatId, stripHtmlTags(htmlMessage), useHtml = false)
            if (code2 in 200..299) {
                return Pair(true, "✅ Надіслано в Telegram (текстовий режим)")
            }
            return Pair(false, formatTelegramError(code2, resp2))
        }
        return Pair(false, formatTelegramError(code1, resp1))
    }

    fun sendHtml(settings: AppSettings, htmlMessage: String, force: Boolean = false): Boolean {
        return sendHtmlDetailed(settings, htmlMessage, force).first
    }

    fun sendNewSignal(settings: AppSettings, s: SignalRecord) {
        val dirEmoji = if (s.direction == "LONG") "🟢 LONG" else "🔴 SHORT"
        val evSign = if (s.expectedEvR >= 0.0) "+" else ""
        val msg = buildString {
            val bypassTag = if (s.sniperBypass) " [🎯 SNIPER BYPASS]" else ""
            val rrLbl = if (s.targetRr >= 2.0) "🔥 SWING 1:${fmt(s.targetRr, 1).replace(".0", "")} (${s.maxHoldHours}h)" else "P_S86 (48h)"
            val exName = ExchangeConfig.displayName(settings.exchange)
            append("<b>⚡ ${exName.uppercase(Locale.US)} AI v28.0 P4 PRO: ${s.symbol} $dirEmoji (${s.aiLeverage}x)$bypassTag</b>\n")
            append("🧠 4-Core AI: <b>${fmt(s.aiProb * 100, 1)}%</b> | EV: <b>$evSign${fmt(s.expectedEvR, 2)}R</b> | ⭐ <b>${s.riskGrade}</b>\n")
            val regLbl = MarketRegimeSnapshot.shortBadge(s.marketRegime)
            append("🎯 Стратегія: <code>${s.strategy}</code> | 📐 <b>$rrLbl</b>\n")
            append("🌊 Режим ринку ШІ: <b>$regLbl</b> | 🕒 <b>${s.session}</b>\n")
            append("⚖️ <b>AI Ризик-Менеджмент</b> (Деп $${fmt(settings.depositUsdt, 0)}):\n")
            append("   • Плече: <b>${s.aiLeverage}x</b> | Маржа: <code>$${fmt(s.marginUsdt, 2)}</code> | Позиція: <code>$${fmt(s.positionSizeUsdt, 2)}</code>\n")
            val aiRkPart = if (s.aiRiskReason.isNotBlank()) " [${s.aiRiskReason}]" else ""
            append("   • Ризик (SL): <b>-$${fmt(s.riskUsdt, 2)}</b> (${fmt(s.riskPct, 2)}%$aiRkPart) | Профіт (TP): <b>+$${fmt(s.estProfitUsdt, 2)}</b>\n")
            append("💰 Maker Вхід: <code>${fmtPrice(s.makerEntryPrice)}</code> (Ринк: ${fmtPrice(s.entryPrice)})\n")
            if (s.tp1Price > 0.0) {
                val p1 = if (s.tp1ClosePct > 0) s.tp1ClosePct else 45
                val p2 = if (s.tp2Price > 0.0) (if (s.tp2ClosePct > 0) s.tp2ClosePct else 35) else 0
                val rem = (100 - p1 - p2).coerceAtLeast(15)
                val bePart = if (s.breakevenPrice > 0.0) " | SL→БУ <code>${fmtPrice(s.breakevenPrice)}</code>" else ""
                append("💰 TP1 ($p1%): <code>${fmtPrice(s.tp1Price)}</code> → <b>${s.tp1Reason.ifBlank { "структура" }}</b>$bePart\n")
                if (s.tp2Price > 0.0) {
                    append("💎 TP2 ($p2%): <code>${fmtPrice(s.tp2Price)}</code> → <b>${s.tp2Reason.ifBlank { "магніт" }}</b>\n")
                    append("✅ TP3 ($rem%): <code>${fmtPrice(s.tpPrice)}</code> → <b>${s.tpReason}</b> (1:${fmt(s.targetRr, 2)})\n")
                } else {
                    append("✅ TP2 ($rem%): <code>${fmtPrice(s.tpPrice)}</code> → <b>${s.tpReason}</b> (1:${fmt(s.targetRr, 2)})\n")
                }
            } else if (s.isOpenTrailStrategy()) {
                val trLbl = if (s.strategy == "S1_4H_SQUEEZE") "2.6 ATR" else "2.2 ATR"
                append("📈 <b>Вихід:</b> Вільний трейлінг-стоп <b>$trLbl</b> без стелі TP (до ${s.maxHoldHours}h)\n")
                if (settings.pyramidEnabled) {
                    append("🔥 <b>Піраміда +0.5R:</b> коли ціна ≥ +1.8R і трейл у БУ — докинути +50% об'єму!\n")
                }
            } else {
                append("✅ TP (100%): <code>${fmtPrice(s.tpPrice)}</code> → <b>${s.tpReason}</b> (1:${fmt(s.targetRr, 2)})\n")
            }
            append("🛑 SL: <code>${fmtPrice(s.slPrice)}</code> (${s.slReason}) | ☠️ Лікв: ~${fmtPrice(s.estLiqPrice)}\n")
            if (s.belowMinNotional) {
                append("⚠️ <i>Позиція &lt;$5 (мін. ліміт $exName) — перевірте обсяг ордера</i>\n")
            }
            append("💸 Fund: ${fmt(s.fundingBps, 2)}bp | OI Δ: <b>${fmt(s.oiDeltaPct, 1)}%</b> | Спред: ${fmt(s.spreadPct, 2)}%\n")
            append("🔗 BTC r_max=<b>${fmt(s.effectiveBtcCorr(), 2)}</b> (72h:${fmt(s.btcCorr72, 2)}) | β-=<b>${fmt(s.btcBetaDown, 2)}</b> | RS24: ${fmt(s.rs24Pct, 1)}%\n")
            if (s.entryTimingLabel.isNotBlank()) {
                append("⚡ <b>${s.entryTimingLabel}</b>\n")
            }
            append("⏳ TTL лімітки: ${if (s.isOpenTrailStrategy()) "60 хв (1H бар)" else "15 хв (Strict Maker)"}")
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
            val uSign = if (s.pnlUsdt >= 0.0) "+" else "-"; append("📊 Результат: <b>${fmt(s.pnlPct, 2)}%</b> (<b>${uSign}$${fmt(kotlin.math.abs(s.pnlUsdt), 2)}</b> | ${fmt(s.pnlR, 2)}R)\n")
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
