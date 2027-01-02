package com.hentaipark.hentai_park

import kotlin.math.ceil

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

    fun success(now: Long, configured: Int = 8) {
        val maxCeiling = configured.coerceAtLeast(1)
        if (maxCeiling < ceiling) ceiling = maxCeiling
        if (now >= restrictedUntil && ceiling < maxCeiling && ++successes >= 3) {
            successes = 0
            ceiling = minOf(maxCeiling, ceiling + 1)
        }
    }
}

internal fun retryDelayMillis(attempt: Int, jitter: Long): Long {
    val base = if (attempt <= 1) 5_000L else 20_000L
    val spread = if (attempt <= 1) 2_000L else 5_000L
    return base + jitter.coerceIn(0L, spread)
}

internal data class TransferRate(val bytesPerSecond: Long, val etaSeconds: Long?)

internal class RateWindow(private val windowMs: Long = 8_000L) {
    private val points = ArrayDeque<Pair<Long, Long>>()
    private var stableRate = false

    fun rate(now: Long, bytes: Long): Long? {
        val last = points.lastOrNull()
        if (last != null && (now <= last.first || now - last.first > windowMs + 2_000 || bytes < last.second)) {
            points.clear()
            stableRate = false
        }
        points.addLast(now to bytes)
        while (points.size > 2 && now - points.first().first > windowMs) points.removeFirst()
        val first = points.first()
        val elapsed = now - first.first
        if (elapsed < 1_500 || bytes <= first.second) {
            stableRate = false
            return null
        }
        val speed = ((bytes - first.second).toDouble() * 1000.0 / elapsed).toLong()
        val mid = points.getOrNull(points.size / 2)
        stableRate = if (mid != null && mid.first > first.first && now > mid.first && points.size >= 3) {
            val r1 = (mid.second - first.second).toDouble() * 1000.0 / (mid.first - first.first)
            val r2 = (bytes - mid.second).toDouble() * 1000.0 / (now - mid.first)
            val hi = maxOf(r1, r2)
            val lo = minOf(r1, r2)
            hi > 0 && lo / hi >= 0.4 && hi / maxOf(lo, 1.0) <= 3.0
        } else {
            false
        }
        return speed
    }

    fun stable(): Boolean = stableRate
}

internal class TransferMeter {
    private val window = RateWindow()
    private var firstDone: Long? = null
    private var firstAt: Long = 0
    private var lastTotal: Long = -1

    fun sample(now: Long, bytes: Long, done: Long, total: Long): TransferRate? {
        if (total != lastTotal || done < (firstDone ?: done)) {
            firstDone = null
            lastTotal = total
        }
        val speed = window.rate(now, bytes)
        if (speed == null) {
            firstDone = done
            firstAt = now
            return null
        }
        if (firstDone == null) {
            firstDone = done
            firstAt = now
        }
        val fd = firstDone ?: done
        val elapsedSec = (now - firstAt) / 1000.0
        val unitsPerSec = if (elapsedSec >= 1.5 && done > fd) (done - fd) / elapsedSec else 0.0
        val eta = if (window.stable() && total > done && unitsPerSec > 0)
            ceil((total - done) / unitsPerSec).toLong().coerceAtLeast(1) else null
        return TransferRate(speed, eta)
    }
}

internal class QueueMeter<K> {
    private val active = mutableMapOf<K, Long>()
    private val window = RateWindow()
    private var bytes = 0L
    private var firstDoneAt: Long? = null
    private var completedUnits = 0L

    fun start(key: K, initial: Long, now: Long) {
        if (active.put(key, initial) == null && active.isEmpty()) {
            firstDoneAt = now
            completedUnits = 0L
        }
    }

    fun update(key: K, value: Long) {
        val prev = active[key] ?: return
        if (value > prev) {
            bytes += value - prev
            active[key] = value
        }
    }

    fun finish(key: K, value: Long?) {
        if (key !in active) return
        if (value != null) update(key, value)
        active.remove(key)
        completedUnits++
    }

    fun sample(now: Long, remainingWorks: Int): TransferRate? {
        if (remainingWorks <= 0 || bytes <= 0) return null
        val speed = window.rate(now, bytes) ?: return null
        val started = firstDoneAt ?: now
        val elapsedSec = (now - started) / 1000.0
        val perSec = if (elapsedSec >= 2.0 && completedUnits > 0) completedUnits / elapsedSec else 0.0
        val eta = if (window.stable() && perSec > 0)
            ceil(remainingWorks / perSec).toLong().coerceAtLeast(1) else null
        return TransferRate(speed, eta)
    }
}