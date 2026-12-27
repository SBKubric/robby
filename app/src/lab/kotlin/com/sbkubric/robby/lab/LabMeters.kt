package com.sbkubric.robby.lab

/**
 * Milliseconds on the contract's 5 ms grid, 0…1000 and one cell above. Cell `i` holds `(5(i-1), 5i]`, so a percentile
 * is within a threshold that is a multiple of 5 exactly when the measured value is.
 */
internal class LabHistogram {
    private val cells = IntArray(LAST + 1)
    var count = 0
        private set
    var max = 0
        private set

    fun add(millis: Long) {
        val value = millis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        cells[((value + STEP - 1L) / STEP).coerceAtMost(LAST.toLong()).toInt()]++
        count++
        max = maxOf(max, value)
    }

    /** Nearest rank: the upper edge of its cell, but never above the largest value seen. */
    fun percentile(percent: Int): Int {
        val rank = (count.toLong() * percent + 99) / 100
        var seen = 0L
        for (cell in 0 until LAST) {
            seen += cells[cell]
            if (seen >= rank) return minOf(cell * STEP, max)
        }
        return max
    }

    private companion object {
        const val STEP = 5
        const val LAST = 1000 / STEP + 1
    }
}

/** Delay above the minimum of the last 30 s. The two clocks need not agree, and either may wrap at 32 bits. */
internal class LabQueueDelay {
    private var base: Int? = null
    private val minima = ArrayDeque<Pair<Long, Int>>() // Receive time and difference, both increasing.

    fun add(receivedAt: Long, sentAt: Long): Int {
        val raw = (receivedAt - sentAt).toInt()
        val difference = raw - (base ?: raw.also { base = it })
        while (minima.isNotEmpty() && minima.last().second >= difference) minima.removeLast()
        minima.addLast(receivedAt to difference)
        while (receivedAt - minima.first().first >= WINDOW_MS) minima.removeFirst()
        return difference - minima.first().second
    }

    private companion object {
        const val WINDOW_MS = 30_000
    }
}
