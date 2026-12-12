package net.aechronis.logger.rollback

import net.aechronis.logger.Logger
import net.aechronis.logger.model.RowRef
import org.sqlite.JDBC
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * `logger/v2/journal.db`: every rollback operation with its collapsed changes and the (week, table, rowid)
 * history rows each change covers. Undo, redo and crash recovery read from here. Losing the file loses
 * undo history only, never logs. One thread owns the connection, so every call is serialized.
 */
internal class RollbackJournal(
    path: Path,
    private val retentionDays: Int,
) : AutoCloseable {
    private val executor =
        Executors.newSingleThreadExecutor(
            Thread
                .ofPlatform()
                .name("logger-journal")
                .daemon(true)
                .factory(),
        )
    private val connection: Connection = executor.submit<Connection> { open(path) }.get()

    private fun open(path: Path): Connection {
        Files.createDirectories(path.toAbsolutePath().parent)
        val connection = JDBC.createConnection("jdbc:sqlite:${path.toAbsolutePath().toString().replace('\\', '/')}", Properties())
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
                statement.execute("PRAGMA journal_mode = WAL")
                statement.execute("PRAGMA synchronous = NORMAL")
                statement.execute("PRAGMA foreign_keys = ON")
                val version =
                    statement.executeQuery("PRAGMA user_version").use {
                        it.next()
                        it.getInt(1)
                    }
                check(version <= SCHEMA_VERSION) { "$path has schema $version, newer than $SCHEMA_VERSION" }
                if (version < SCHEMA_VERSION) DDL.forEach(statement::execute)
                // Checked by column, not version, so a stop between the ALTER and the version bump can't fail the next start.
                val hasResidual =
                    statement.executeQuery("PRAGMA table_info(rollback_change)").use {
                        generateSequence { if (it.next()) it.getString("name") else null }.any { name -> name == "residual" }
                    }
                if (!hasResidual) statement.execute("ALTER TABLE rollback_change ADD COLUMN residual INTEGER NOT NULL DEFAULT 0")
                statement.execute("PRAGMA user_version = $SCHEMA_VERSION")
            }
        } catch (error: Throwable) {
            runCatching { connection.close() }
            throw error
        }
        return connection
    }

    private fun <T> async(block: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(block, executor)

    private fun <T> transaction(block: () -> T): T {
        connection.autoCommit = false
        try {
            return block().also { connection.commit() }
        } catch (error: Throwable) {
            runCatching { connection.rollback() }
            throw error
        } finally {
            connection.autoCommit = true
        }
    }

    private fun update(
        sql: String,
        vararg args: Any?,
    ): Int =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }

    /** Persists a prepared operation and its changes; also drops finished operations past the retention window. */
    fun insertOperationAsync(
        operation: RollbackOperation,
        changes: List<RollbackChange>,
    ): CompletableFuture<Long> =
        async {
            transaction {
                // A week file is purged only once its last day is past retention, so operations are kept a week longer:
                // the rows they marked must never outlive what [clampRestoreAsync] knows they moved.
                val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong() + 7)
                update(
                    "DELETE FROM rollback_operation WHERE ts < ? AND status IN (?, ?, ?)",
                    cutoff,
                    RollbackStatus.APPLIED.value,
                    RollbackStatus.UNDONE.value,
                    RollbackStatus.FAILED.value,
                )
                val id =
                    connection
                        .prepareStatement(
                            "INSERT INTO rollback_operation (ts, actor_uuid, actor_name, instance_uuid, kind, query_desc, target_ts, " +
                                "safe_mode, status, change_count, skipped_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                        ).use { statement ->
                            listOf(
                                operation.timestamp,
                                operation.actorUuid.toString(),
                                operation.actorName,
                                operation.instanceUuid.toString(),
                                operation.kind.value,
                                operation.queryDesc,
                                operation.targetTs,
                                if (operation.safeMode) 1 else 0,
                                operation.status.value,
                                operation.blockChangeCount,
                                operation.skippedChangeCount,
                            ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                            statement.executeQuery().use {
                                it.next()
                                it.getLong(1)
                            }
                        }
                insertChanges(id, changes)
                id
            }
        }

    private fun insertChanges(
        operationId: Long,
        changes: List<RollbackChange>,
    ) {
        connection.prepareStatement("INSERT INTO rollback_change VALUES (${List(21) { "?" }.joinToString()}, 0)").use { statement ->
            for (change in changes) {
                listOf(
                    operationId,
                    change.sequence,
                    change.changeKind.value,
                    if (change.applied) 1 else 0,
                    change.x,
                    change.y,
                    change.z,
                    change.beforeBlockState,
                    change.beforeBlockNbt,
                    change.beforeBlockHandler,
                    change.afterBlockState,
                    change.afterBlockNbt,
                    change.afterBlockHandler,
                    change.storageSource,
                    change.storageId,
                    change.itemData,
                    change.amount,
                    change.inventoryPlayerUuid?.toString(),
                    change.inventorySlot,
                    change.beforeItemData,
                    change.afterItemData,
                ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.addBatch()
            }
            statement.executeBatch()
        }
        connection.prepareStatement("INSERT INTO rollback_ref VALUES (?, ?, ?, ?, ?)").use { statement ->
            for (change in changes) {
                for (ref in change.refs) {
                    statement.setLong(1, operationId)
                    statement.setInt(2, change.sequence)
                    statement.setString(3, ref.week.toString())
                    statement.setString(4, ref.table)
                    statement.setLong(5, ref.id)
                    statement.addBatch()
                }
            }
            statement.executeBatch()
        }
    }

    fun startOperationAsync(
        operationId: Long,
        expectedStatus: RollbackStatus,
        targetStatus: RollbackStatus,
    ): CompletableFuture<Void> =
        async {
            val updated =
                update(
                    "UPDATE rollback_operation SET status = ? WHERE id = ? AND status = ?",
                    targetStatus.value,
                    operationId,
                    expectedStatus.value,
                )
            check(updated == 1) { "rollback operation $operationId changed state concurrently" }
        }.thenAccept {}

    /** Startup: an operation still mid-apply was cut off by a crash or a kill and needs a staff check. */
    fun markInterruptedOperationsAsync(): CompletableFuture<Int> =
        async {
            update(
                "UPDATE rollback_operation SET status = ? WHERE status IN (?, ?, ?)",
                RollbackStatus.RECOVERY_REQUIRED.value,
                RollbackStatus.APPLYING.value,
                RollbackStatus.UNDOING.value,
                RollbackStatus.REDOING.value,
            )
        }

    fun hasRecoveryRequiredAsync(
        instanceUuid: UUID,
        includeGlobalState: Boolean = false,
    ): CompletableFuture<Boolean> =
        async {
            connection
                .prepareStatement(
                    """
                    SELECT 1 FROM rollback_operation o
                    WHERE o.status IN (?, ?, ?, ?)
                      AND (o.instance_uuid = ? OR (? AND EXISTS (
                        SELECT 1 FROM rollback_change c WHERE c.operation_id = o.id AND c.kind IN (?, ?))))
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    listOf(
                        RollbackStatus.RECOVERY_REQUIRED.value,
                        RollbackStatus.APPLYING.value,
                        RollbackStatus.UNDOING.value,
                        RollbackStatus.REDOING.value,
                        instanceUuid.toString(),
                        if (includeGlobalState) 1 else 0,
                        RollbackChangeKind.STORAGE.value,
                        RollbackChangeKind.INVENTORY.value,
                    ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                    statement.executeQuery().use { it.next() }
                }
        }

    fun acknowledgeRecoveryAsync(): CompletableFuture<Int> =
        async {
            update(
                "UPDATE rollback_operation SET status = ? WHERE status IN (?, ?, ?, ?)",
                RollbackStatus.FAILED.value,
                RollbackStatus.RECOVERY_REQUIRED.value,
                RollbackStatus.APPLYING.value,
                RollbackStatus.UNDOING.value,
                RollbackStatus.REDOING.value,
            )
        }

    fun markRecoveryRequiredAsync(operationId: Long): CompletableFuture<Boolean> =
        async {
            update(
                "UPDATE rollback_operation SET status = ? WHERE id = ? AND status IN (?, ?, ?)",
                RollbackStatus.RECOVERY_REQUIRED.value,
                operationId,
                RollbackStatus.APPLYING.value,
                RollbackStatus.UNDOING.value,
                RollbackStatus.REDOING.value,
            ) == 1
        }

    /**
     * Records which changes landed (storage changes with the amount that really moved), then sets the
     * history rows they cover to [rolledBack] through the log writer.
     */
    fun completeOperationAsync(
        operationId: Long,
        appliedChanges: List<RollbackChange>,
        rolledBack: Boolean,
        skippedCount: Int,
    ): CompletableFuture<Void> =
        async {
            transaction {
                connection.prepareStatement("UPDATE rollback_change SET applied = 1, amount = ? WHERE operation_id = ? AND seq = ?").use {
                    for (change in appliedChanges) {
                        it.setObject(1, change.amount)
                        it.setLong(2, operationId)
                        it.setInt(3, change.sequence)
                        it.addBatch()
                    }
                    it.executeBatch()
                }
                val updated =
                    update(
                        "UPDATE rollback_operation SET status = ?, completed_ts = ?, change_count = ?, skipped_count = ? " +
                            "WHERE id = ? AND status = ?",
                        RollbackStatus.APPLIED.value,
                        System.currentTimeMillis(),
                        appliedChanges.size,
                        skippedCount,
                        operationId,
                        RollbackStatus.APPLYING.value,
                    )
                check(updated == 1) { "rollback operation $operationId changed state concurrently" }
                pendMark(operationId, rolledBack)
            }
        }.thenCompose { mark(operationId, appliedChanges, rolledBack) }

    /**
     * Sets the new status after an undo or redo. A replay can move fewer items than recorded (container full
     * or emptied), so each container change keeps only what this replay moved, and one that moved nothing is
     * dropped: the next undo or redo never takes or adds more than this one did. What an undo could not take
     * back stays in the world, so it is added to `residual` for [clampRestoreAsync].
     */
    fun completeReplayAsync(
        operation: RollbackOperation,
        expectedStatus: RollbackStatus,
        targetStatus: RollbackStatus,
        targetRolledBack: Boolean,
        applied: List<RollbackChange>,
    ): CompletableFuture<Void> =
        async {
            transaction {
                val updated =
                    update(
                        "UPDATE rollback_operation SET status = ?, completed_ts = ? WHERE id = ? AND status = ?",
                        targetStatus.value,
                        System.currentTimeMillis(),
                        operation.id,
                        expectedStatus.value,
                    )
                check(updated == 1) { "rollback operation ${operation.id} changed state concurrently" }
                val moved = applied.filter { it.changeKind == RollbackChangeKind.STORAGE }.associate { it.sequence to it.amount }
                val undo = targetStatus == RollbackStatus.UNDONE
                connection
                    .prepareStatement(
                        "UPDATE rollback_change SET applied = ?, amount = ?, residual = residual + ? WHERE operation_id = ? AND seq = ?",
                    ).use {
                        for (change in findChanges(operation.id, appliedOnly = true)) {
                            if (change.changeKind != RollbackChangeKind.STORAGE) continue
                            val amount = moved[change.sequence]
                            it.setInt(1, if (amount == null) 0 else 1)
                            it.setObject(2, amount ?: change.amount)
                            it.setInt(3, if (undo) (change.amount ?: 0) - (amount ?: 0) else 0)
                            it.setLong(4, operation.id)
                            it.setInt(5, change.sequence)
                            it.addBatch()
                        }
                        it.executeBatch()
                    }
                pendMark(operation.id, targetRolledBack)
                findChanges(operation.id, appliedOnly = true)
            }
        }.thenCompose { mark(operation.id, it, targetRolledBack) }

    /** Inside the status transaction: the history marks are owed until [mark] confirms them. */
    private fun pendMark(
        operationId: Long,
        rolledBack: Boolean,
    ) {
        update("INSERT OR REPLACE INTO rollback_pending_mark VALUES (?, ?)", operationId, if (rolledBack) 1 else 0)
    }

    /**
     * The marks commit in the week files after the journal commits. A crash or a failed week write in between
     * leaves the pending row behind, and [retryPendingMarksAsync] applies it before the next rollback is planned,
     * so container deltas are never planned twice.
     */
    private fun mark(
        operationId: Long,
        changes: List<RollbackChange>,
        rolledBack: Boolean,
    ): CompletableFuture<Void> {
        val refs = changes.flatMap(RollbackChange::refs)
        val marked = if (refs.isEmpty()) CompletableFuture.completedFuture(Unit) else Logger.store.markRolledBack(refs, rolledBack)
        return marked
            .thenCompose {
                async {
                    // Only this mark's own debt: an undo or redo that ran meanwhile owes the opposite value.
                    update(
                        "DELETE FROM rollback_pending_mark WHERE operation_id = ? AND rolled_back = ?",
                        operationId,
                        if (rolledBack) 1 else 0,
                    )
                }
            }.exceptionally { failure ->
                println("[Logger] failed to mark ${refs.size} history rows of rollback $operationId rolled_back=$rolledBack: $failure")
                0
            }.thenAccept {}
    }

    /** Re-applies history marks left owed by a crash or a failed week write. Completes with how many are still owed. */
    fun retryPendingMarksAsync(): CompletableFuture<Int> =
        async {
            val pending = ArrayList<Pair<Long, Boolean>>()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT operation_id, rolled_back FROM rollback_pending_mark").use {
                    while (it.next()) pending += it.getLong(1) to (it.getInt(2) != 0)
                }
            }
            pending.map { (id, rolledBack) -> mark(id, findChanges(id, appliedOnly = true), rolledBack) }
        }.thenCompose { marks -> CompletableFuture.allOf(*marks.toTypedArray()) }
            .thenCompose {
                async {
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT COUNT(*) FROM rollback_pending_mark").use {
                            it.next()
                            it.getInt(1)
                        }
                    }
                }
            }

    /**
     * A rollback that moved only part of a container group (items gone, or container full) still marks every
     * row of it, so a restore that summed those rows would put back more than was ever taken. Each restore
     * group is clamped to what the rollbacks now holding its rows' marks really moved, less what later restores
     * already put back from them. Rows no journal entry covers any more (past retention) stay unclamped.
     * ponytail: loads the refs of every applied container change in the journal (container rows only, bounded
     * by retention); index rollback_ref by row if that grows. A restore counts with what it holds now: its
     * amount while applied, plus whatever an undo could not take back (`residual`).
     */
    fun clampRestoreAsync(groups: List<StorageChangePlan>): CompletableFuture<List<StorageChangePlan>> =
        async {
            class Moved(
                val operationId: Long,
                val amount: Int,
            ) {
                val refs = HashSet<RowRef>()
            }
            val rollbacks = HashMap<Pair<Long, Int>, Moved>()
            val restores = HashMap<Pair<Long, Int>, Moved>()
            connection
                .prepareStatement(
                    """
                    SELECT o.id, o.kind, c.seq,
                      CASE WHEN o.status = ? AND c.applied = 1 THEN c.amount ELSE 0 END + CASE WHEN o.kind = ? THEN c.residual ELSE 0 END,
                      r.week, r.tbl, r.row_id
                    FROM rollback_operation o
                    JOIN rollback_change c ON c.operation_id = o.id
                    JOIN rollback_ref r ON r.operation_id = c.operation_id AND r.seq = c.seq
                    WHERE c.kind = ? AND ((o.status = ? AND c.applied = 1 AND o.kind IN (?, ?)) OR (o.kind = ? AND c.residual <> 0))
                    """.trimIndent(),
                ).use { statement ->
                    listOf(
                        RollbackStatus.APPLIED.value,
                        RollbackOperationKind.RESTORE.value,
                        RollbackChangeKind.STORAGE.value,
                        RollbackStatus.APPLIED.value,
                        RollbackOperationKind.ROLLBACK.value,
                        RollbackOperationKind.RESTORE.value,
                        RollbackOperationKind.RESTORE.value,
                    ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                    statement.executeQuery().use {
                        while (it.next()) {
                            val id = it.getLong(1)
                            val target = if (it.getString(2) == RollbackOperationKind.ROLLBACK.value) rollbacks else restores
                            val moved = target.getOrPut(id to it.getInt(3)) { Moved(id, it.getInt(4)) }
                            moved.refs += RowRef(LocalDate.parse(it.getString(5)), it.getString(6), it.getLong(7))
                        }
                    }
                }
            // The newest applied rollback covering a row is the one its mark came from.
            val owner = HashMap<RowRef, Moved>()
            for (moved in rollbacks.values) {
                for (ref in moved.refs) {
                    val current = owner[ref]
                    if (current == null || current.operationId < moved.operationId) owner[ref] = moved
                }
            }
            groups.mapNotNull { group ->
                val sources = group.refs.mapNotNullTo(HashSet()) { owner[it] }
                if (sources.isEmpty()) return@mapNotNull group
                // Signed: what the rollbacks took (< 0) or added, plus what later restores already moved the other way.
                var net = 0
                for (source in sources) {
                    net += source.amount
                    for (restore in restores.values) {
                        if (restore.operationId > source.operationId && restore.refs.any(source.refs::contains)) net += restore.amount
                    }
                }
                val room = -net
                val amount =
                    when {
                        group.amount > 0 && room > 0 -> minOf(group.amount, room)
                        group.amount < 0 && room < 0 -> maxOf(group.amount, room)
                        else -> 0
                    }
                if (amount == 0) null else group.copy(amount = amount)
            }
        }

    fun updateStatusAsync(
        operationId: Long,
        status: RollbackStatus,
    ): CompletableFuture<Void> =
        async {
            update("UPDATE rollback_operation SET status = ? WHERE id = ?", status.value, operationId)
        }.thenAccept {}

    fun findLatestOperationAsync(actorUuid: UUID): CompletableFuture<RollbackOperation?> =
        async {
            connection
                .prepareStatement(
                    "SELECT * FROM rollback_operation WHERE actor_uuid = ? AND status IN (?, ?) ORDER BY id DESC LIMIT 1",
                ).use { statement ->
                    statement.setString(1, actorUuid.toString())
                    statement.setString(2, RollbackStatus.APPLIED.value)
                    statement.setString(3, RollbackStatus.UNDONE.value)
                    statement.executeQuery().use { if (it.next()) operation(it) else null }
                }
        }

    fun findChangesAsync(
        operationId: Long,
        appliedOnly: Boolean = false,
    ): CompletableFuture<List<RollbackChange>> = async { findChanges(operationId, appliedOnly) }

    private fun findChanges(
        operationId: Long,
        appliedOnly: Boolean,
    ): List<RollbackChange> {
        val refs = HashMap<Int, MutableList<RowRef>>()
        query("SELECT seq, week, tbl, row_id FROM rollback_ref WHERE operation_id = ?", operationId) {
            refs.getOrPut(it.getInt(1)) { mutableListOf() } += RowRef(LocalDate.parse(it.getString(2)), it.getString(3), it.getLong(4))
        }
        val changes = mutableListOf<RollbackChange>()
        val applied = if (appliedOnly) " AND applied = 1" else ""
        query("SELECT * FROM rollback_change WHERE operation_id = ?$applied ORDER BY seq", operationId) {
            changes += change(it, refs[it.getInt("seq")].orEmpty())
        }
        return changes
    }

    private fun query(
        sql: String,
        operationId: Long,
        row: (ResultSet) -> Unit,
    ) = connection.prepareStatement(sql).use { statement: PreparedStatement ->
        statement.setLong(1, operationId)
        statement.executeQuery().use { while (it.next()) row(it) }
    }

    private fun ResultSet.intOrNull(column: String): Int? = getInt(column).takeUnless { wasNull() }

    private fun operation(rs: ResultSet) =
        RollbackOperation(
            id = rs.getLong("id"),
            timestamp = rs.getLong("ts"),
            completedTimestamp = rs.getLong("completed_ts").takeUnless { rs.wasNull() },
            actorUuid = UUID.fromString(rs.getString("actor_uuid")),
            actorName = rs.getString("actor_name"),
            instanceUuid = UUID.fromString(rs.getString("instance_uuid")),
            kind = RollbackOperationKind.fromValue(rs.getString("kind")),
            queryDesc = rs.getString("query_desc"),
            targetTs = rs.getLong("target_ts"),
            safeMode = rs.getInt("safe_mode") != 0,
            status = RollbackStatus.fromValue(rs.getString("status")),
            blockChangeCount = rs.getInt("change_count"),
            skippedChangeCount = rs.getInt("skipped_count"),
        )

    private fun change(
        rs: ResultSet,
        refs: List<RowRef>,
    ) = RollbackChange(
        operationId = rs.getLong("operation_id"),
        sequence = rs.getInt("seq"),
        changeKind = RollbackChangeKind.fromValue(rs.getString("kind")),
        refs = refs,
        applied = rs.getInt("applied") != 0,
        x = rs.intOrNull("x"),
        y = rs.intOrNull("y"),
        z = rs.intOrNull("z"),
        beforeBlockState = rs.getString("before_state"),
        beforeBlockNbt = rs.getBytes("before_nbt"),
        beforeBlockHandler = rs.getString("before_handler"),
        afterBlockState = rs.getString("after_state"),
        afterBlockNbt = rs.getBytes("after_nbt"),
        afterBlockHandler = rs.getString("after_handler"),
        storageSource = rs.getString("storage_source"),
        storageId = rs.getString("storage_id"),
        itemData = rs.getBytes("item"),
        amount = rs.intOrNull("amount"),
        inventoryPlayerUuid = rs.getString("player_uuid")?.let(UUID::fromString),
        inventorySlot = rs.intOrNull("slot"),
        beforeItemData = rs.getBytes("before_item"),
        afterItemData = rs.getBytes("after_item"),
    )

    override fun close() {
        executor.submit { connection.close() }.get(10, TimeUnit.SECONDS)
        executor.shutdown()
    }

    private companion object {
        const val SCHEMA_VERSION = 3

        val DDL =
            listOf(
                """CREATE TABLE IF NOT EXISTS rollback_operation (id INTEGER PRIMARY KEY, ts INTEGER NOT NULL, completed_ts INTEGER,
                   actor_uuid TEXT NOT NULL, actor_name TEXT NOT NULL, instance_uuid TEXT NOT NULL, kind TEXT NOT NULL,
                   query_desc TEXT NOT NULL, target_ts INTEGER NOT NULL, safe_mode INTEGER NOT NULL, status TEXT NOT NULL,
                   change_count INTEGER NOT NULL, skipped_count INTEGER NOT NULL)""",
                "CREATE INDEX IF NOT EXISTS rollback_operation_actor ON rollback_operation(actor_uuid, id)",
                "CREATE INDEX IF NOT EXISTS rollback_operation_status ON rollback_operation(status)",
                "CREATE INDEX IF NOT EXISTS rollback_operation_ts ON rollback_operation(ts)",
                """CREATE TABLE IF NOT EXISTS rollback_change (
                   operation_id INTEGER NOT NULL REFERENCES rollback_operation(id) ON DELETE CASCADE, seq INTEGER NOT NULL,
                   kind TEXT NOT NULL, applied INTEGER NOT NULL, x INTEGER, y INTEGER, z INTEGER,
                   before_state TEXT, before_nbt BLOB, before_handler TEXT, after_state TEXT, after_nbt BLOB, after_handler TEXT,
                   storage_source TEXT, storage_id TEXT, item BLOB, amount INTEGER,
                   player_uuid TEXT, slot INTEGER, before_item BLOB, after_item BLOB, residual INTEGER NOT NULL DEFAULT 0,
                   PRIMARY KEY (operation_id, seq))""",
                """CREATE TABLE IF NOT EXISTS rollback_ref (
                   operation_id INTEGER NOT NULL REFERENCES rollback_operation(id) ON DELETE CASCADE, seq INTEGER NOT NULL,
                   week TEXT NOT NULL, tbl TEXT NOT NULL, row_id INTEGER NOT NULL)""",
                "CREATE INDEX IF NOT EXISTS rollback_ref_operation ON rollback_ref(operation_id)",
                """CREATE TABLE IF NOT EXISTS rollback_pending_mark (
                   operation_id INTEGER PRIMARY KEY REFERENCES rollback_operation(id) ON DELETE CASCADE,
                   rolled_back INTEGER NOT NULL)""",
            )
    }
}
