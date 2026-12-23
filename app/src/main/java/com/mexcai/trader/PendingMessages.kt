package com.mexcai.trader

import java.util.concurrent.atomic.AtomicBoolean

/**
 * v28.12: Telegram messages that failed because of the network (a phone changes networks all the time). They are sent
 * again later, oldest first, and are dropped after [ttlMs]: an entry signal is worthless when it is too old.
 */
class PendingMessages(private val maxSize: Int = 30, private val ttlMs: Long = 30L * 60_000L) {

    private class Item(val html: String, val createdAtMs: Long)

    private val queue = ArrayDeque<Item>()
    private val flushing = AtomicBoolean(false)

    fun add(html: String, nowMs: Long) = synchronized(queue) {
        while (queue.size >= maxSize) queue.removeFirst()
        queue.addLast(Item(html, nowMs))
    }

    fun size(): Int = synchronized(queue) { queue.size }

    /**
     * Sends queued messages until the first failure and returns how many were sent. A late message says how old it is.
     * [send] runs outside the lock, so a slow network does not block the thread that adds a new message.
     */
    fun flush(nowMs: Long, send: (String) -> Boolean): Int {
        if (!flushing.compareAndSet(false, true)) return 0
        var sent = 0
        try {
            while (true) {
                val item = synchronized(queue) {
                    while (queue.isNotEmpty() && nowMs - queue.first().createdAtMs > ttlMs) queue.removeFirst()
                    queue.firstOrNull()
                } ?: return sent
                val ageMin = (nowMs - item.createdAtMs) / 60_000L
                val text = if (ageMin >= 2L) "⏱ <b>Із затримкою $ageMin хв (не було мережі)</b>\n${item.html}" else item.html
                if (!send(text)) return sent
                synchronized(queue) { queue.remove(item) }
                sent++
            }
        } finally {
            flushing.set(false)
        }
    }
}
