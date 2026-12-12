package net.aechronis.logger.storage

import net.aechronis.logger.model.LogEvent
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.model.LogRow
import net.aechronis.logger.model.RowRef
import net.aechronis.logger.model.SnapshotRow
import net.aechronis.logger.model.SumRow
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The whole storage API. One writer thread owns every write; lookups run on a 2-thread read pool
 * over WAL snapshots, so they never wait for the writer and the writer never waits for them.
 */
class LogStore(
    dir: Path,
    queueCapacity: Int,
    flushMillis: Long,
    retentionDays: Int,
    private val alertSink: (String) -> Unit,
    /** Every staff member's uuid for `u:#staff` / `e:#staff`. Called on a read thread, never the tick. */
    private val staff: () -> Collection<UUID> = { emptyList() },
) : AutoCloseable {
    private val partitions = Partitions(dir)
    private val metrics = Metrics()
    private val writer = Writer(partitions, metrics, queueCapacity, flushMillis, retentionDays, ::alert)
    private val readers: ExecutorService =
        Executors.newFixedThreadPool(
            2,
            Thread
                .ofPlatform()
                .name("logger-read-", 0)
                .daemon(true)
                .factory(),
        )
    private val checkpointer =
        Executors.newSingleThreadScheduledExecutor(
            Thread
                .ofPlatform()
                .name("logger-checkpoint")
                .daemon(true)
                .factory(),
        )
    private val lastAlert = AtomicLong()

    init {
        val now = System.currentTimeMillis()
        val current = Partitions.weekOf(now)
        partitions.forWrite(current)
        partitions.forWrite(current.minusWeeks(1))
        writer.start()
        checkpointer.scheduleWithFixedDelay(::checkpoint, 1, 1, TimeUnit.SECONDS)
    }

    private fun checkpoint() =
        partitions.openWeeks().forEach { week ->
            runCatching(week::checkpoint).onFailure { println("[Logger] checkpoint of ${week.path} failed: $it") }
        }

    /** Non-blocking, safe from any thread. A full queue drops the event, counts it and alerts staff. */
    fun record(event: LogEvent) {
        if (writer.offer(event)) return
        metrics.dropped.incrementAndGet()
        alert("logger queue full (${writer.queue.size}), dropping events")
    }

    /** Blocks while the queue is full. Dev seeding only. */
    internal fun recordBlocking(event: LogEvent) = writer.put(event)

    /** Barrier: completes once everything recorded before this call is committed. */
    fun flush(): CompletableFuture<Unit> = writer.flush()

    /** Newest first, at most [limit] rows. */
    fun query(
        query: LogQuery,
        limit: Int,
    ): CompletableFuture<List<LogRow>> = CompletableFuture.supplyAsync({ QueryCompiler.run(partitions, expand(query), limit) }, readers)

    /** Every matching row, uncapped, oldest first within each table, fed to [consumer] on one read thread. */
    fun stream(
        query: LogQuery,
        consumer: (LogRow) -> Unit,
    ): CompletableFuture<Unit> = CompletableFuture.supplyAsync({ QueryCompiler.stream(partitions, expand(query), consumer) }, readers)

    /** The newest [limit] inventory snapshots of one player (name or uuid), after a flush so a fresh one shows. */
    fun snapshots(
        user: String,
        limit: Int,
    ): CompletableFuture<List<SnapshotRow>> = flush().thenApplyAsync({ QueryCompiler.snapshots(partitions, user, limit) }, readers)

    /** `#count`: every matching row, uncapped. */
    fun count(query: LogQuery): CompletableFuture<Long> =
        CompletableFuture.supplyAsync({ QueryCompiler.count(partitions, expand(query)) }, readers)

    /** `#sum`: matching rows grouped by user, action and material, largest group first. */
    fun sum(query: LogQuery): CompletableFuture<List<SumRow>> =
        CompletableFuture.supplyAsync({ QueryCompiler.sum(partitions, expand(query)) }, readers)

    fun explain(
        query: LogQuery,
        limit: Int,
        shape: QueryShape = QueryShape.ROWS,
    ): CompletableFuture<List<String>> =
        CompletableFuture.supplyAsync({
            QueryCompiler.explain(partitions, expand(query), limit, shape)
        }, readers)

    fun markRolledBack(
        refs: Collection<RowRef>,
        value: Boolean,
    ): CompletableFuture<Unit> =
        writer.submit {
            // A purged week has nothing left to mark; opening it for writing would recreate an empty file.
            val existing = partitions.weeks().toSet()
            refs.filter { it.week in existing }.groupBy { it.week to it.table }.forEach { (key, group) ->
                partitions.forWrite(key.first).setRolledBack(key.second, group.map(RowRef::id), value)
            }
        }

    /** Deletes whole weeks that ended at or before [before]. Returns how many were deleted. */
    fun purge(before: Long): CompletableFuture<Int> = writer.submit { writer.purge(before).size }

    fun stats(): StoreStats = metrics.snapshot(writer.queue.size, writer.queue.size + writer.queue.remainingCapacity(), partitions.files())

    /** `#staff` in `u:`/`e:` becomes the staff uuids. With nobody on staff, `u:#staff` matches nothing. */
    private fun expand(query: LogQuery): LogQuery {
        fun List<String>.hasStaff() = any { it.equals(STAFF, ignoreCase = true) }
        if (!query.users.hasStaff() && !query.excludeUsers.hasStaff()) return query
        val uuids = staff().map(UUID::toString)

        fun List<String>.expanded() = if (hasStaff()) filterNot { it.equals(STAFF, ignoreCase = true) } + uuids else this
        val users = query.users.expanded().ifEmpty { if (query.users.isEmpty()) emptyList() else listOf(NOBODY) }
        return query.copy(users = users, excludeUsers = query.excludeUsers.expanded())
    }

    /** Rate-limited to one message a minute. */
    private fun alert(message: String) {
        val now = System.currentTimeMillis()
        val last = lastAlert.get()
        if (now - last < 60_000 || !lastAlert.compareAndSet(last, now)) return
        alertSink(message)
    }

    private companion object {
        const val STAFF = "#staff"

        /** A uuid no player has, so an empty staff list filters everything out instead of nothing. */
        const val NOBODY = "00000000-0000-0000-0000-000000000000"
    }

    /** Stops intake, drains the queue (30 s cap), checkpoints and closes every file. */
    override fun close() {
        checkpointer.shutdown()
        checkpointer.awaitTermination(30, TimeUnit.SECONDS)
        readers.shutdown()
        if (!readers.awaitTermination(5, TimeUnit.SECONDS)) readers.shutdownNow()
        writer.stop(30_000)
    }
}
