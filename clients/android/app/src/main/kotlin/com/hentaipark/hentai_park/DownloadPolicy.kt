package com.hentaipark.hentai_park

import kotlin.math.ceil

/** Confined to the service main thread. Never cancel active work to lower a limit. */
internal class SiteWindow {
    private var ceiling = 2
    private var successes = 0
    private var restrictedUntil = 0L

    fun limit(configured: Int, constrained: Boolean, now: Long): Int =
        if (constrained || now < restrictedUntil) 1 else minOf(configured.coerceAtLeast(1), ceiling)

    fun slow(now: Long) {
        ceiling = 1
        successes = 0
        restrictedUntil = now + 10_000
    }

    fun success(now: Long) {
        if (now >= restrictedUntil && ++successes >= 3) {
            successes = 0
            ceiling = minOf(8, ceiling + 1)
        }
    }
}

internal data class TransferRate(val bytesPerSecond: Long, val etaSeconds: Long?)

// Use monotonic time and only count newly reported bytes. A page or chapter
// counter is not a byte count, so estimate its remaining time independently.
internal class TransferMeter {
    private data class Point(val time: Long, val bytes: Long, val done: Long, val total: Long)
    private val samples = ArrayDeque<Point>()

    fun sample(now: Long, bytes: Long, done: Long, total: Long): TransferRate? {
        val last = samples.lastOrNull()
        if (last != null && (now <= last.time || now - last.time > 6000 || bytes < last.bytes ||
                done < last.done || total != last.total)) samples.clear()
        samples.addLast(Point(now, bytes, done, total))
        while (samples.size > 1 && now - samples.first().time > 6000) samples.removeFirst()
        val first = samples.first()
        val elapsed = now - first.time
        if (elapsed < 500) return null
        val speed = ((bytes - first.bytes).toDouble() * 1000 / elapsed).toLong()
        return TransferRate(speed, remainingSeconds(total - done))
    }

    fun remainingSeconds(remaining: Long): Long? {
        val first = samples.firstOrNull() ?: return null
        val last = samples.last()
        if (remaining <= 0 || last.done <= first.done || last.bytes <= first.bytes) return null
        return ceil(remaining.toDouble() / (last.done - first.done) * (last.time - first.time) / 1000).toLong()
    }
}

// Include short transfers that finish between two notification ticks.
internal class QueueMeter<K> {
    private val active = mutableMapOf<K, Long>()
    private var bytes = 0L
    private var completed = 0L
    private val samples = TransferMeter()

    fun start(key: K, initial: Long) { active[key] = initial }
    fun update(key: K, value: Long) {
        val previous = active[key] ?: return
        if (value > previous) {
            bytes += value - previous
            active[key] = value
        }
    }
    fun finish(key: K, value: Long?) {
        if (value != null && key in active) {
            update(key, value)
            completed++
        }
        active.remove(key)
    }
    fun sample(now: Long, remaining: Int): TransferRate? {
        // The catalog can grow during a scan. Keep the speed window independent
        // of the changing queue length and estimate from actual completions.
        val rate = samples.sample(now, bytes, completed, 0L) ?: return null
        val eta = samples.remainingSeconds(remaining.toLong())
        return TransferRate(rate.bytesPerSecond, eta)
    }
}
