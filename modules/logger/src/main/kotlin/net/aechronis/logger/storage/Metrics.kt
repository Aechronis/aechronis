package net.aechronis.logger.storage

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class StoreStats(
    val queueDepth: Int,
    val queueCapacity: Int,
    val rowsPerSecond: Map<String, Double>,
    val totalRows: Map<String, Long>,
    val lastBatch: Int,
    val averageBatch: Double,
    val commitP50Millis: Double,
    val commitP99Millis: Double,
    val dropped: Long,
    val failed: Long,
    val files: List<Pair<String, Long>>,
)

/** Writer counters. Rates are measured over the window between two [sampleRates] calls. */
internal class Metrics {
    val dropped = AtomicLong()
    val failed = AtomicLong()
    private val totals = ConcurrentHashMap<String, AtomicLong>()
    private val commitNanos = LongArray(1024)
    private var commits = 0L
    private var batchRows = 0L

    @Volatile
    var lastBatch = 0
        private set

    @Volatile
    private var rates: Map<String, Double> = emptyMap()
    private var rateSample: Map<String, Long> = emptyMap()
    private var rateSampleAt = System.nanoTime()

    @Synchronized
    fun recordCommit(
        rows: Map<String, Int>,
        nanos: Long,
    ) {
        rows.forEach { (table, count) -> totals.computeIfAbsent(table) { AtomicLong() }.addAndGet(count.toLong()) }
        val batch = rows.values.sum()
        commitNanos[(commits % commitNanos.size).toInt()] = nanos
        commits++
        batchRows += batch
        lastBatch = batch
    }

    @Synchronized
    fun sampleRates() {
        val now = System.nanoTime()
        val seconds = (now - rateSampleAt) / 1e9
        val current = totals.mapValues { it.value.get() }
        if (seconds > 0) rates = current.mapValues { (table, total) -> (total - (rateSample[table] ?: 0L)) / seconds }
        rateSample = current
        rateSampleAt = now
    }

    @Synchronized
    fun snapshot(
        queueDepth: Int,
        queueCapacity: Int,
        files: List<Pair<String, Long>>,
    ): StoreStats {
        val latencies = commitNanos.copyOf(minOf(commits, commitNanos.size.toLong()).toInt()).sorted()

        fun percentile(p: Double): Double = if (latencies.isEmpty()) 0.0 else latencies[((latencies.size - 1) * p).toInt()] / 1e6
        return StoreStats(
            queueDepth = queueDepth,
            queueCapacity = queueCapacity,
            rowsPerSecond = rates,
            totalRows = totals.mapValues { it.value.get() },
            lastBatch = lastBatch,
            averageBatch = if (commits == 0L) 0.0 else batchRows.toDouble() / commits,
            commitP50Millis = percentile(0.5),
            commitP99Millis = percentile(0.99),
            dropped = dropped.get(),
            failed = failed.get(),
            files = files,
        )
    }
}
