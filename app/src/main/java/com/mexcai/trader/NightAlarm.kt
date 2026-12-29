package com.mexcai.trader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * Loud alarm for new signals at night (v28.13). In 2021-2026 every third trade opened at the 00:00 or 04:00 UTC close,
 * that is 02:00 or 06:00 in Kyiv (03:00 or 07:00 in summer), and without them the result was half as large.
 *
 * The system plays the alarm sound of the phone at the alarm volume, also in silent mode, and repeats it until the
 * notification is opened. If nobody reacts, it rings again after a pause, at most [ROUNDS] times and only while the
 * entry is still valid.
 */
object NightAlarm {
    const val CHANNEL = "mexc_ai_night_alarm"
    const val NOTIF_ID = 1002
    const val FROM_HOUR = 23
    const val TO_HOUR = 8
    const val ROUNDS = 3
    const val RING_MS = 120_000L
    const val PAUSE_MS = 300_000L
    const val TEST_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun isNight(nowMs: Long): Boolean {
        val hour = Calendar.getInstance(kyivTimeZone()).apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
        return hour >= FROM_HOUR || hour < TO_HOUR
    }

    /** The tested entry is valid for 90 minutes after the 4H close. */
    fun entryValidUntil(createdAtMs: Long): Long = (createdAtMs / 14_400_000L) * 14_400_000L + 5_400_000L

    fun textFor(signals: List<SignalRecord>): Pair<String, String> {
        val first = signals.first()
        val title = if (signals.size == 1) "⏰ Новий сигнал: ${first.symbol} ${first.direction}" else "⏰ Нові сигнали: ${signals.size}"
        val lines = signals.joinToString("\n") {
            val stake = if (it.marginUsdt > 0.0) " • 💰 маржа ${it.stakeText()}" else ""
            "${it.symbol} ${it.direction}$stake • вхід ≈ ${PriceFmt.fmt(it.makerEntryPrice)} • SL ${PriceFmt.fmt(it.effectiveSlPrice())}"
        }
        val c = Calendar.getInstance(kyivTimeZone()).apply { timeInMillis = entryValidUntil(first.createdAt) }
        val until = String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
        return Pair(title, "$lines\nВхід дійсний до $until")
    }

    /** Never throws: a phone that refuses the alarm must not stop the scanner. */
    fun ringForSignals(context: Context, signals: List<SignalRecord>) {
        if (signals.isEmpty()) return
        try {
            val (title, text) = textFor(signals)
            ring(context, title, text, untilMs = entryValidUntil(signals.first().createdAt))
        } catch (e: Exception) {
            AppRuntime.lastScanStatus = "Нічний будильник не запустився: ${e.message}"
        }
    }

    fun test(context: Context): String {
        ring(context, "⏰ Перевірка нічного будильника", "Так дзвонитиме телефон, коли вночі з'явиться новий сигнал", ringMs = TEST_MS, rounds = 1)
        return describeState(context)
    }

    @Synchronized
    fun ring(
        context: Context,
        title: String,
        text: String,
        untilMs: Long = Long.MAX_VALUE,
        ringMs: Long = RING_MS,
        rounds: Int = ROUNDS,
        pauseMs: Long = PAUSE_MS
    ) {
        val ctx = context.applicationContext
        stop(ctx)
        post(ctx, title, text, ringMs)
        job = scope.launch {
            delay(ringMs)
            manager(ctx).cancel(NOTIF_ID)
            for (i in 2..rounds) {
                delay(pauseMs)
                if (!isActive || System.currentTimeMillis() >= untilMs) break
                post(ctx, title, text, ringMs)
                delay(ringMs)
                manager(ctx).cancel(NOTIF_ID)
            }
        }
    }

    /** "Turn off" was pressed, the notification was swiped away or the app was opened. */
    @Synchronized
    fun stop(context: Context) {
        job?.cancel()
        job = null
        manager(context.applicationContext).cancel(NOTIF_ID)
    }

    private fun manager(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun ensureChannel(context: Context) {
        val nm = manager(context)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        // "None" as the alarm sound of the phone would make this alarm silent
        val hasAlarmSound = try {
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM) != null
        } catch (_: Exception) {
            true
        }
        val sound = RingtoneManager.getDefaultUri(if (hasAlarmSound) RingtoneManager.TYPE_ALARM else RingtoneManager.TYPE_RINGTONE)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "⏰ Нічний будильник (нові сигнали)", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(
                    sound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 800L, 400L, 800L, 400L, 800L)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    private fun post(ctx: Context, title: String, text: String, ringMs: Long) {
        ensureChannel(ctx)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(ctx, NOTIF_ID, Intent(ctx, MainActivity::class.java), flags)
        val off = PendingIntent.getBroadcast(ctx, NOTIF_ID, Intent(ctx, NightAlarmReceiver::class.java), flags)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setDeleteIntent(off)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Вимкнути", off)
            // If the app is killed while it rings, the system still ends the sound
            .setTimeoutAfter(ringMs + 60_000L)
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT
        manager(ctx).notify(NOTIF_ID, n)
    }

    /** What could keep the alarm silent on this phone, in plain words. */
    fun describeState(context: Context): String {
        val nm = manager(context)
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return "❌ Сповіщення програми вимкнені. Увімкніть їх у налаштуваннях телефона."
        }
        if (nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return "❌ Канал «Нічний будильник» вимкнено в налаштуваннях сповіщень програми."
        }
        if (nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE) {
            return "❌ Увімкнено «Повна тиша»: у цьому режимі не дзвонить жоден будильник."
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val max = am?.getStreamMaxVolume(AudioManager.STREAM_ALARM) ?: 0
        val pct = if (max > 0) (am?.getStreamVolume(AudioManager.STREAM_ALARM) ?: 0) * 100 / max else 100
        return if (pct < 50) "⚠️ Гучність будильника лише $pct%. Підніміть її в налаштуваннях звуку телефона."
        else "✅ Дзвонить ${TEST_MS / 1000} секунд. Гучність будильника $pct%."
    }
}

class NightAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) = NightAlarm.stop(context)
}
