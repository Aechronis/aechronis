package net.aechronis.logger.storage

import net.aechronis.logger.model.LogEvent
import java.sql.SQLException
import java.time.LocalDate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The only thread that writes to week files. Events arrive through a bounded queue; tasks
 * ([submit]) such as rolled-back marks and purges run between batches on the same thread.
 */
internal class Writer(
    private val partitions: Partitions,
    private val metrics: Metrics,
    capacity: Int,
    private val flushMillis: Long,
    private val retentionDays: Int,
    private val alert: (String) -> Unit,
) {
    val queue = ArrayBlockingQueue<LogEvent>(capacity)
    private val tasks = ConcurrentLinkedQueue<() -> Unit>()
    private val flushes = ConcurrentLinkedQueue<Pair<Long, CompletableFuture<Unit>>>()
    private val enqueued = AtomicLong()

    @Volatile
    private var processed = 0L

    @Volatile
    private var accepting = true

    @Volatile
    private var stopDeadline = Long.MAX_VALUE
    private var nextMaintenance = 0L
    private var nextPurge = 0L
    private val thread =
        Thread
            .ofPlatform()
            .name("logger-writer")
            .daemon(true)
            .unstarted(::run)

    fun start() = thread.start()

    /** Non-blocking; false when stopped or the queue is full. */
    fun offer(event: LogEvent): Boolean {
        if (!accepting || !queue.offer(event)) return false
        enqueued.incrementAndGet()
        return true
    }

    /** Blocks while the queue is full. Only for the dev seeder. */
    fun put(event: LogEvent) {
        check(accepting) { "writer is stopped" }
        queue.put(event)
        enqueued.incrementAndGet()
    }

    /** Completes once every event offered before this call has been committed (or given up on). */
    fun flush(): CompletableFuture<Unit> {
        val target = enqueued.get()
        if (processed >= target) return CompletableFuture.completedFuture(Unit)
        return CompletableFuture<Unit>().also { flushes += target to it }
    }

    fun <T> submit(task: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        if (!accepting) return future.apply { completeExceptionally(IllegalStateException("writer is stopped")) }
        tasks += { runCatching(task).fold(future::complete, future::completeExceptionally) }
        return future
    }

    /** Stops intake, drains the queue for at most [drainMillis] and closes every week file. */
    fun stop(drainMillis: Long) {
        accepting = false
        stopDeadline = System.currentTimeMillis() + drainMillis
        thread.join(drainMillis + 5_000)
        if (thread.isAlive) {
            println("[Logger] writer did not stop in time; ${queue.size} events lost")
            thread.interrupt()
        }
    }

    private fun run() {
        val batch = ArrayList<LogEvent>(BATCH_SIZE)
        try {
            while (true) {
                val first = queue.poll(flushMillis, TimeUnit.MILLISECONDS)
                if (first != null) {
                    batch += first
                    queue.drainTo(batch, BATCH_SIZE - 1)
                    write(batch)
                    processed += batch.size
                    batch.clear()
                }
                completeFlushes()
                generateSequence { tasks.poll() }.forEach { it() }
                maintain()
                if (!accepting && (queue.isEmpty() || System.currentTimeMillis() > stopDeadline)) break
            }
        } catch (_: InterruptedException) {
            // stop() timed out
        } finally {
            if (queue.isNotEmpty()) {
                metrics.dropped.addAndGet(queue.size.toLong())
                println("[Logger] dropped ${queue.size} events still queued at shutdown")
            }
            processed = Long.MAX_VALUE
            completeFlushes()
            generateSequence { tasks.poll() }.forEach { it() }
            partitions.close()
        }
    }

    private fun write(batch: List<LogEvent>) {
        val byWeek = LinkedHashMap<LocalDate, MutableList<LogEvent>>()
        for (event in batch) byWeek.getOrPut(Partitions.weekOf(event.ts)) { ArrayList() } += event
        for ((start, events) in byWeek) writeWeek(start, events)
    }

    private fun writeWeek(
        start: LocalDate,
        events: List<LogEvent>,
    ) {
        var backoff = 500L
        var quarantined = false
        while (true) {
            try {
                val week = partitions.forWrite(start)
                val began = System.nanoTime()
                val skipped = ArrayList<RuntimeException>()
                val counts = week.insert(events) { _, error -> skipped += error }
                metrics.recordCommit(counts, System.nanoTime() - began)
                if (skipped.isNotEmpty()) {
                    metrics.failed.addAndGet(skipped.size.toLong())
                    alert("logger skipped ${skipped.size} events it could not encode: ${skipped.first()}")
                    skipped.first().printStackTrace()
                }
                return
            } catch (error: SQLException) {
                // A week that turns corrupt while open is moved aside once; the batch then goes to a fresh file.
                if (Partitions.isCorrupt(error) && !quarantined) {
                    quarantined = true
                    alert("logger week $start is corrupt, moving it aside: ${error.message}")
                    runCatching { partitions.quarantineOpen(start, error) }
                        .onFailure { println("[Logger] could not move corrupt week $start aside: $it") }
                    continue
                }
                // Disk full, I/O and lock errors pass: keep retrying while the queue absorbs new events.
                if (isTransient(error) && System.currentTimeMillis() + backoff < stopDeadline) {
                    alert("logger write to week $start failed, retrying in ${backoff}ms: ${error.message}")
                    Thread.sleep(backoff)
                    backoff = minOf(backoff * 2, 30_000)
                    continue
                }
                fail(start, events, error)
                return
            } catch (error: Exception) {
                // Runtime errors and file errors (a corrupt week that cannot be moved aside) fail this batch only.
                fail(start, events, error)
                return
            }
        }
    }

    private fun fail(
        start: LocalDate,
        events: List<LogEvent>,
        error: Exception,
    ) {
        metrics.failed.addAndGet(events.size.toLong())
        alert("logger dropped ${events.size} events for week $start: $error")
        error.printStackTrace()
    }

    private fun completeFlushes() {
        flushes.removeIf { (target, future) -> (processed >= target).also { if (it) future.complete(Unit) } }
    }

    private fun maintain() {
        val now = System.currentTimeMillis()
        if (now < nextMaintenance) return
        nextMaintenance = now + 10_000
        metrics.sampleRates()
        partitions.closeIdle(now, IDLE_MINUTES)
        if (now >= nextPurge) {
            nextPurge = now + TimeUnit.DAYS.toMillis(1)
            purge(now - TimeUnit.DAYS.toMillis(retentionDays.toLong()))
        }
    }

    /** Writer thread only. */
    fun purge(before: Long): List<LocalDate> =
        partitions.deleteBefore(before).also { deleted ->
            if (deleted.isNotEmpty()) println("[Logger] purged weeks ${deleted.joinToString()}")
        }

    private companion object {
        const val BATCH_SIZE = 5000
        const val IDLE_MINUTES = 10L

        /** SQLITE_BUSY, SQLITE_LOCKED, SQLITE_IOERR, SQLITE_FULL, SQLITE_CANTOPEN. */
        fun isTransient(error: SQLException) = (error.errorCode and 0xFF) in setOf(5, 6, 10, 13, 14)
    }
}
