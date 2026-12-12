package net.aechronis.logger.storage

import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.LogEvent
import net.aechronis.utils.ItemOrigin
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import org.sqlite.JDBC
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.LocalDate
import java.util.Properties
import java.util.concurrent.ConcurrentLinkedQueue

/** Thrown when a reader reaches a week file that was closed under it; the caller reopens and retries. */
internal class WeekClosedException : RuntimeException()

/**
 * One self-contained week: every event table, its own dictionaries and the CLI views.
 *
 * The write connection, its statements and the dictionary caches belong to the writer thread.
 * Readers borrow query-only connections from a small pool (one per read thread at most), and the
 * checkpoint thread keeps one more connection that only folds the WAL back into the main file.
 */
internal class WeekFile(
    val start: LocalDate,
    val path: Path,
) : AutoCloseable {
    private val url = "jdbc:sqlite:${path.toAbsolutePath().toString().replace('\\', '/')}"

    // Only the current and previous week take writes all day; older weeks are opened by the odd long lookup
    // or rollback mark and stay open 10 minutes, so their writer stays small.
    private val writeConnection: Connection =
        connect(readOnly = false, large = start >= Partitions.weekOf(System.currentTimeMillis()).minusWeeks(1))
    private val statements = HashMap<String, PreparedStatement>()
    private var dictionaries: WeekDictionaries? = null
    private val readers = ConcurrentLinkedQueue<Connection>()
    private val checkpointLock = Any()
    private var checkpointConnection: Connection? = null

    @Volatile
    var lastUsed: Long = System.nanoTime()
        private set

    @Volatile
    private var closed = false

    init {
        try {
            writeConnection.createStatement().use { statement ->
                // The checkpoint thread folds the WAL back; this is only the fallback if it falls behind.
                statement.execute("PRAGMA wal_autocheckpoint = 65536")
                statement.execute("PRAGMA journal_size_limit = 67108864")
                val version =
                    statement.executeQuery("PRAGMA user_version").use {
                        it.next()
                        it.getInt(1)
                    }
                check(version <= Tables.SCHEMA_VERSION) { "$path has schema $version, newer than ${Tables.SCHEMA_VERSION}" }
                if (version < Tables.SCHEMA_VERSION) {
                    writeConnection.autoCommit = false
                    // A new file (version 0) gets the whole schema from the DDL; an older one is migrated first.
                    if (version > 0) {
                        for (step in version + 1..Tables.SCHEMA_VERSION) Tables.migrations[step].orEmpty().forEach(statement::execute)
                    }
                    Tables.ddl.forEach(statement::execute)
                    statement.execute("PRAGMA user_version = ${Tables.SCHEMA_VERSION}")
                    writeConnection.commit()
                    writeConnection.autoCommit = true
                }
            }
        } catch (error: Throwable) {
            runCatching { writeConnection.close() }
            throw error
        }
    }

    /**
     * [large]: 64 MB page cache, for the hot weeks' write connection only. Every other connection gets 8 MB, so a
     * `t:30d` lookup over five open weeks stays far below the ~1.5 GB of private native memory it could take
     * otherwise. Readers keep the 256 MB mmap window: mapped pages are the OS file cache, shared by every
     * connection and reclaimable, and without it an index scan such as `u:<builder> #count` ran 2x slower.
     */
    private fun connect(
        readOnly: Boolean,
        large: Boolean = false,
    ): Connection {
        val connection = JDBC.createConnection(url, Properties())
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
                if (!readOnly) statement.execute("PRAGMA journal_mode = WAL")
                statement.execute("PRAGMA synchronous = NORMAL")
                statement.execute("PRAGMA temp_store = MEMORY")
                statement.execute("PRAGMA cache_size = ${if (large) -65536 else -8192}")
                statement.execute("PRAGMA mmap_size = ${if (large || readOnly) 268435456 else 0}")
                if (readOnly) statement.execute("PRAGMA query_only = 1")
            }
        } catch (error: Throwable) {
            runCatching { connection.close() }
            throw error
        }
        return connection
    }

    /** Runs [block] on a query-only connection. Safe from any thread. */
    fun <T> read(block: (Connection) -> T): T {
        lastUsed = System.nanoTime()
        val connection =
            synchronized(this) {
                if (closed) throw WeekClosedException()
                readers.poll() ?: connect(readOnly = true)
            }
        try {
            return block(connection)
        } finally {
            synchronized(this) { if (closed) runCatching { connection.close() } else readers.add(connection) }
        }
    }

    /**
     * Checkpoint thread only: copies committed WAL frames into the main file. PASSIVE never blocks
     * the writer, so the fsyncs it costs overlap with the next batches instead of stalling them.
     */
    fun checkpoint() {
        synchronized(checkpointLock) {
            if (closed) return
            val connection = checkpointConnection ?: connect(readOnly = false).also { checkpointConnection = it }
            connection.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }
        }
    }

    /**
     * Writer thread only: inserts [events] in one transaction. Returns row counts per table. An event that
     * cannot be encoded goes to [skip] instead of failing the whole batch.
     */
    fun insert(
        events: List<LogEvent>,
        skip: (LogEvent, RuntimeException) -> Unit,
    ): Map<String, Int> {
        lastUsed = System.nanoTime()
        val dictionaries = dictionaries ?: WeekDictionaries(writeConnection).also { dictionaries = it }
        val counts = HashMap<String, Int>()
        writeConnection.autoCommit = false
        try {
            for (event in events) {
                val table = Tables.of(event)
                val values =
                    try {
                        table.row(event, dictionaries)
                    } catch (error: RuntimeException) {
                        skip(event, error)
                        continue
                    }
                val statement = statements.getOrPut(table.name) { writeConnection.prepareStatement(table.insertSql) }
                values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.addBatch()
                counts.merge(table.name, 1, Int::plus)
            }
            for (name in counts.keys) statements.getValue(name).executeBatch()
            writeConnection.commit()
            return counts
        } catch (error: Throwable) {
            statements.values.forEach { runCatching { it.clearBatch() } }
            runCatching { writeConnection.rollback() }
            // Ids handed out inside the failed transaction no longer exist.
            this.dictionaries = null
            throw error
        } finally {
            runCatching { writeConnection.autoCommit = true }
        }
    }

    /** Writer thread only. */
    fun setRolledBack(
        table: String,
        ids: Collection<Long>,
        value: Boolean,
    ) {
        lastUsed = System.nanoTime()
        writeConnection.autoCommit = false
        try {
            writeConnection.prepareStatement("UPDATE $table SET rolled_back = ? WHERE id = ?").use { statement ->
                for (id in ids) {
                    statement.setInt(1, if (value) 1 else 0)
                    statement.setLong(2, id)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            writeConnection.commit()
        } catch (error: Throwable) {
            runCatching { writeConnection.rollback() }
            throw error
        } finally {
            runCatching { writeConnection.autoCommit = true }
        }
    }

    /** Writer thread only: folds the WAL back into the main file and closes every connection. */
    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            generateSequence { readers.poll() }.forEach { runCatching { it.close() } }
        }
        synchronized(checkpointLock) { checkpointConnection?.let { runCatching(it::close) } }
        statements.values.forEach { runCatching { it.close() } }
        statements.clear()
        runCatching {
            writeConnection.createStatement().use {
                it.execute("PRAGMA optimize")
                it.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            }
        }
        writeConnection.close()
    }
}

/** Writer-side caches of one week's dictionaries, loaded fully on first write. */
private class WeekDictionaries(
    private val connection: Connection,
) : Dictionaries {
    private val users = HashMap<Actor, Int>()
    private val states = HashMap<String, Int>()
    private val items = HashMap<Int, MutableList<Pair<ByteArray, Int>>>()
    private val origins = HashMap<Pair<String, Int>, Int>()

    init {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id, uuid, name FROM users").use { rows ->
                while (rows.next()) {
                    val uuid = rows.getString(2).takeIf(String::isNotEmpty)?.let(java.util.UUID::fromString)
                    users[Actor(uuid, rows.getString(3))] = rows.getInt(1)
                }
            }
            statement.executeQuery("SELECT id, value FROM states").use { rows ->
                while (rows.next()) states[rows.getString(2)] = rows.getInt(1)
            }
            statement.executeQuery("SELECT id, hash, value FROM items").use { rows ->
                while (rows.next()) items.getOrPut(rows.getInt(2)) { mutableListOf() } += rows.getBytes(3) to rows.getInt(1)
            }
            statement.executeQuery("SELECT id, source, user, ts FROM origins").use { rows ->
                while (rows.next()) origins[rows.getString(2) to rows.getInt(3)] = rows.getInt(1)
            }
        }
    }

    override fun user(actor: Actor): Int =
        users.getOrPut(actor) { insert("INSERT INTO users(uuid, name) VALUES (?, ?)", actor.uuid?.toString() ?: "", actor.name) }

    override fun state(block: Block): Int {
        val state = block.state()
        return states.getOrPut(state) { insert("INSERT INTO states(value) VALUES (?)", state) }
    }

    override fun item(item: ItemStack): Int {
        val key = Codecs.itemKey(item)
        val hash = key.contentHashCode()
        val bucket = items.getOrPut(hash) { mutableListOf() }
        bucket.firstOrNull { it.first.contentEquals(key) }?.let { return it.second }
        val id = insert("INSERT INTO items(hash, value) VALUES (?, ?)", hash, key)
        bucket += key to id
        return id
    }

    override fun origin(
        item: ItemStack?,
        ts: Long,
    ): Int {
        val origin = item?.let(ItemOrigin::origin) ?: return 0
        val key = origin.source to user(Actor(origin.actorUuid, origin.actorName))
        return origins.getOrPut(key) { insert("INSERT INTO origins(source, user, ts) VALUES (?, ?, ?)", key.first, key.second, ts) }
    }

    private fun insert(
        sql: String,
        vararg values: Any,
    ): Int =
        connection.prepareStatement("$sql RETURNING id").use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use {
                it.next()
                it.getInt(1)
            }
        }
}
