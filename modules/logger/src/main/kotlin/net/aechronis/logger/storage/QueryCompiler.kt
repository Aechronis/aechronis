package net.aechronis.logger.storage

import net.aechronis.logger.model.ActivityRow
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockRow
import net.aechronis.logger.model.ContainerRow
import net.aechronis.logger.model.ItemAction
import net.aechronis.logger.model.ItemRow
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.model.LogRow
import net.aechronis.logger.model.MessageKind
import net.aechronis.logger.model.MessageRow
import net.aechronis.logger.model.RowRef
import net.aechronis.logger.model.SessionAction
import net.aechronis.logger.model.SessionRow
import net.aechronis.logger.model.SnapshotAction
import net.aechronis.logger.model.SnapshotRow
import net.aechronis.logger.model.StoredEnum
import net.aechronis.logger.model.SumRow
import net.aechronis.logger.model.fromId
import net.aechronis.logger.utils.ItemCodec
import net.aechronis.utils.ItemOrigin
import net.minestom.server.item.ItemStack
import java.sql.Connection
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

/** What a lookup asks of the store: the rows themselves, their count, or `#sum` groups. */
enum class QueryShape { ROWS, COUNT, SUM }

/**
 * Turns a [LogQuery] into per-week SQL. Names and materials resolve to that week's dictionary ids
 * first, so the event tables only ever compare integers; a week with no matching user or material
 * is skipped without a query. Weeks run newest first with `LIMIT remaining`.
 */
internal object QueryCompiler {
    /** Above this many chunks the IN-list stops paying off; the x/z/y bounds still apply. */
    private const val MAX_CHUNKS = 4096

    /** Which dictionary a table's material column points into; [NONE] compares the material SQL as text. */
    private enum class Dictionary { STATES, ITEMS, NONE }

    /**
     * How lookups read one table (alias `t`): the columns after `id, ts, uuid, name`, extra joins, the
     * SQL that `a:` compares, the SQL for the material that `b:`/`e:`/`#sum` compare (a dictionary id, or
     * text when [dictionary] is NONE, which `b:` never matches), and the row decoder (columns from
     * index 5). [chunked] tables have a `chunk` column for area seeks; [rollbackable] ones a
     * `rolled_back` mark. Tables not searched [byDefault] answer only when `a:` names them.
     */
    private class Source(
        val table: Table<*>,
        val columns: String,
        val joins: String,
        val action: String,
        val material: String,
        val dictionary: Dictionary,
        val actionName: (ResultSet) -> String,
        val chunked: Boolean = true,
        val rollbackable: Boolean = false,
        val byDefault: Boolean = true,
        val decode: (ResultSet, RowRef, Actor) -> LogRow,
    )

    /** Columns and joins that read a row's origin mark: source, actor uuid, actor name (null when clean). */
    private const val ORIGIN = "og.source, ou.uuid, ou.name"
    private const val ORIGIN_JOINS = "LEFT JOIN origins og ON og.id = t.tainted LEFT JOIN users ou ON ou.id = og.user"

    private fun origin(
        rs: ResultSet,
        index: Int,
    ): ItemOrigin.Origin? =
        rs.getString(index)?.let { source ->
            ItemOrigin.Origin(
                source,
                rs.getString(index + 1).takeIf(String::isNotEmpty)?.let(UUID::fromString),
                rs.getString(index + 2),
            )
        }

    /** A dictionary item (stored without its mark) with the row's origin mark put back. */
    private fun item(
        rs: ResultSet,
        index: Int,
        origin: ItemOrigin.Origin?,
    ): ItemStack = ItemCodec.decodeItem(rs.getBytes(index)).let { item -> origin?.let { ItemOrigin.withOrigin(item, it) } ?: item }

    /** The `#sum` action column (index 2) as an enum name. */
    private inline fun <reified E> enumName(): (ResultSet) -> String where E : Enum<E>, E : StoredEnum =
        { rs -> fromId<E>(rs.getInt(2)).name.lowercase() }

    private val block =
        Source(
            Tables.block,
            "t.x, t.y, t.z, o.value, n.value, t.old_nbt, t.new_nbt, t.action, t.rolled_back, $ORIGIN",
            "CROSS JOIN states o ON o.id = t.old_state CROSS JOIN states n ON n.id = t.new_state $ORIGIN_JOINS",
            "t.action",
            "CASE WHEN t.action IN (${BlockAction.entries.filter { it.removes }.joinToString { "${it.id}" }}) " +
                "THEN t.old_state ELSE t.new_state END",
            Dictionary.STATES,
            enumName<BlockAction>(),
            rollbackable = true,
        ) { rs, ref, actor ->
            BlockRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                oldState = rs.getString(8),
                newState = rs.getString(9),
                oldNbt = Codecs.unpack(rs.getBytes(10)),
                newNbt = Codecs.unpack(rs.getBytes(11)),
                action = fromId<BlockAction>(rs.getInt(12)),
                rolledBack = rs.getInt(13) != 0,
                origin = origin(rs, 14),
            )
        }

    private val container =
        Source(
            Tables.container,
            "t.x, t.y, t.z, i.value, t.amount, t.rolled_back, $ORIGIN",
            "CROSS JOIN items i ON i.id = t.item $ORIGIN_JOINS",
            "(t.amount > 0)",
            "t.item",
            Dictionary.ITEMS,
            { if (it.getInt(2) == 1) "deposit" else "withdraw" },
            rollbackable = true,
        ) { rs, ref, actor ->
            val origin = origin(rs, 11)
            ContainerRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                item = item(rs, 8, origin),
                amount = rs.getInt(9),
                rolledBack = rs.getInt(10) != 0,
                origin = origin,
            )
        }

    private val item =
        Source(
            Tables.item,
            "t.x, t.y, t.z, i.value, t.amount, t.action, $ORIGIN",
            "CROSS JOIN items i ON i.id = t.item $ORIGIN_JOINS",
            "t.action",
            "t.item",
            Dictionary.ITEMS,
            enumName<ItemAction>(),
        ) { rs, ref, actor ->
            val origin = origin(rs, 11)
            ItemRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                item = item(rs, 8, origin),
                amount = rs.getInt(9),
                action = fromId<ItemAction>(rs.getInt(10)),
                origin = origin,
            )
        }

    // Chat, commands and sessions flood a lookup, so like CoreProtect they show only when a: asks for them.
    private val message =
        Source(
            Tables.message,
            "t.x, t.y, t.z, t.kind, t.text, t.cancelled",
            "",
            "t.kind",
            "''",
            Dictionary.NONE,
            enumName<MessageKind>(),
            chunked = false,
            byDefault = false,
        ) { rs, ref, actor ->
            MessageRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                kind = fromId<MessageKind>(rs.getInt(8)),
                text = rs.getString(9),
                cancelled = rs.getInt(10) != 0,
            )
        }

    private val session =
        Source(
            Tables.session,
            "t.x, t.y, t.z, t.action, t.ip",
            "",
            "t.action",
            "''",
            Dictionary.NONE,
            enumName<SessionAction>(),
            chunked = false,
            byDefault = false,
        ) { rs, ref, actor ->
            SessionRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                action = fromId<SessionAction>(rs.getInt(8)),
                ip = rs.getString(9),
            )
        }

    private val activity =
        Source(
            Tables.activity,
            "t.x, t.y, t.z, tu.uuid, tu.name, t.kind, t.target, t.detail",
            "LEFT JOIN users tu ON tu.id = t.target_user",
            "t.kind",
            "t.target",
            Dictionary.NONE,
            { it.getString(2) },
        ) { rs, ref, actor ->
            ActivityRow(
                ref = ref,
                ts = rs.getLong(2),
                actor = actor,
                x = rs.getInt(5),
                y = rs.getInt(6),
                z = rs.getInt(7),
                targetActor = rs.getString(9)?.let { Actor(rs.getString(8).takeIf(String::isNotEmpty)?.let(UUID::fromString), it) },
                kind = rs.getString(10),
                target = rs.getString(11),
                detail = rs.getString(12),
            )
        }

    private val sources = listOf(block, container, item, message, session, activity)

    /**
     * One week's dictionary ids for the query's names and materials. A null include list means the query
     * names materials of that dictionary but this week has none of them, so its tables are skipped.
     */
    private class WeekIds(
        val users: List<Int>,
        val excludedUsers: List<Int>,
        val states: Materials,
        val items: Lazy<Materials>,
    ) {
        fun of(source: Source) = if (source.dictionary == Dictionary.ITEMS) items.value else states
    }

    private class Materials(
        val include: List<Int>?,
        val exclude: List<Int>,
    )

    private class Sql(
        val text: String,
        val args: List<Any>,
    )

    /** Newest first, at most [limit] rows; each week's tables are merged by (ts, rowid). */
    fun run(
        partitions: Partitions,
        query: LogQuery,
        limit: Int,
    ): List<LogRow> {
        val rows = ArrayList<LogRow>()
        for (week in weeks(partitions, query)) {
            val remaining = limit - rows.size
            if (remaining <= 0) break
            partitions.read(week) { connection ->
                val ids = resolve(connection, query) ?: return@read
                val weekRows =
                    sources(query).flatMap { source ->
                        perUser(ids).flatMap { one ->
                            val sql = sql(QueryShape.ROWS, source, query, one, remaining) ?: return@flatMap emptyList()
                            select(connection, sql) { rs -> source.decode(rs, RowRef(week, source.table.name, rs.getLong(1)), actor(rs)) }
                        }
                    }
                rows += weekRows.sortedWith(compareByDescending<LogRow> { it.ts }.thenByDescending { it.ref.id }).take(remaining)
            }
        }
        return rows
    }

    /**
     * Every matching row, uncapped, oldest first within each table (weeks oldest first, one table after
     * the other). Rollback planning collapses rows per position, so it never needs a merge across tables.
     */
    fun stream(
        partitions: Partitions,
        query: LogQuery,
        consumer: (LogRow) -> Unit,
    ) {
        for (week in weeks(partitions, query).asReversed()) {
            partitions.read(week) { connection ->
                val ids = resolve(connection, query) ?: return@read
                for (source in sources(query)) {
                    val sql = sql(QueryShape.ROWS, source, query, ids, 0, oldestFirst = true) ?: continue
                    connection.prepareStatement(sql.text).use { statement ->
                        sql.args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                        statement.executeQuery().use { rs ->
                            while (rs.next()) consumer(source.decode(rs, RowRef(week, source.table.name, rs.getLong(1)), actor(rs)))
                        }
                    }
                }
            }
        }
    }

    /** The newest [limit] death and logout snapshots of one player (name or uuid), across weeks. */
    fun snapshots(
        partitions: Partitions,
        user: String,
        limit: Int,
    ): List<SnapshotRow> {
        val rows = ArrayList<SnapshotRow>()
        for (week in partitions.weeks()) {
            if (rows.size >= limit) break
            partitions.read(week) { connection ->
                val ids = resolve(connection, LogQuery(users = listOf(user))) ?: return@read
                val sql =
                    Sql(
                        "SELECT t.id, t.ts, u.uuid, u.name, t.action, t.data FROM ${Tables.snapshot.name} t " +
                            "CROSS JOIN users u ON u.id = t.user WHERE t.user IN (${marks(ids.users.size)}) " +
                            "ORDER BY t.ts DESC, t.id DESC LIMIT ?",
                        ids.users + (limit - rows.size),
                    )
                rows +=
                    select(connection, sql) { rs ->
                        SnapshotRow(
                            RowRef(week, Tables.snapshot.name, rs.getLong(1)),
                            rs.getLong(2),
                            actor(rs),
                            fromId<SnapshotAction>(rs.getInt(5)),
                            Codecs.unpack(rs.getBytes(6))!!,
                        )
                    }
            }
        }
        return rows
    }

    /** `#count`: matching rows over every week, uncapped. */
    fun count(
        partitions: Partitions,
        query: LogQuery,
    ): Long =
        weeks(partitions, query).sumOf { week ->
            partitions.read(week) { connection ->
                val ids = resolve(connection, query) ?: return@read 0L
                sources(query).sumOf { source ->
                    val sql = sql(QueryShape.COUNT, source, query, ids, 0) ?: return@sumOf 0L
                    select(connection, sql) { it.getLong(1) }.single()
                }
            } ?: 0L
        }

    /** `#sum`: matching rows grouped by user, action and material (state properties dropped), largest first. */
    fun sum(
        partitions: Partitions,
        query: LogQuery,
    ): List<SumRow> {
        val totals = HashMap<Triple<String, String, String>, Long>()
        for (week in weeks(partitions, query)) {
            partitions.read(week) { connection ->
                val ids = resolve(connection, query) ?: return@read
                for (source in sources(query)) {
                    val sql = sql(QueryShape.SUM, source, query, ids, 0) ?: continue
                    select(connection, sql) { rs ->
                        val material =
                            when (source.dictionary) {
                                Dictionary.ITEMS -> itemMaterial(rs.getBytes(3))
                                Dictionary.STATES -> rs.getString(3).substringBefore('[')
                                Dictionary.NONE -> rs.getString(3)
                            }
                        Triple(rs.getString(1), source.actionName(rs), material) to rs.getLong(4)
                    }.forEach { (key, n) -> totals.merge(key, n, Long::plus) }
                }
            }
        }
        return totals.map { (key, n) -> SumRow(key.first, key.second, key.third, n) }.sortedByDescending { it.count }
    }

    /** `EXPLAIN QUERY PLAN` of each searched table for [query] on the newest week that has a file. */
    fun explain(
        partitions: Partitions,
        query: LogQuery,
        limit: Int,
        shape: QueryShape,
    ): List<String> {
        val week = weeks(partitions, query).firstOrNull() ?: return listOf("no week file")
        return partitions.read(week) { connection ->
            val ids = resolve(connection, query) ?: return@read listOf("no matching user in $week")
            sources(query).flatMap { source ->
                (if (shape == QueryShape.ROWS) perUser(ids) else listOf(ids)).flatMap { one ->
                    val sql = sql(shape, source, query, one, limit) ?: return@flatMap listOf("${source.table.name}: skipped")
                    listOf("${source.table.name}:") +
                        select(connection, Sql("EXPLAIN QUERY PLAN ${sql.text}", sql.args)) { it.getString("detail") }
                }
            }
        } ?: emptyList()
    }

    /**
     * Newest-first rows of several users: an IN list can't give ts order from the (user, ts) index, so SQLite
     * would sort every row those users have in the week before the LIMIT. One indexed query per user, each
     * LIMIT remaining, and [run]'s merge by (ts, id) costs at most users x remaining rows instead.
     */
    private fun perUser(ids: WeekIds): List<WeekIds> =
        if (ids.users.size <= 1) listOf(ids) else ids.users.map { WeekIds(listOf(it), ids.excludedUsers, ids.states, ids.items) }

    private fun weeks(
        partitions: Partitions,
        query: LogQuery,
    ): List<LocalDate> =
        partitions.weeks().filter { start ->
            val from = Partitions.startMillis(start)
            val to = Partitions.startMillis(start.plusWeeks(1))
            (query.since == null || to > query.since) && (query.until == null || from <= query.until)
        }

    private fun sources(query: LogQuery): List<Source> =
        sources.filter { source ->
            if (query.actions.isEmpty()) {
                source.byDefault
            } else {
                source.table.actions.keys
                    .any(query.actions::contains)
            }
        }

    /** Null when the query names users and none exist in this week. */
    private fun resolve(
        connection: Connection,
        query: LogQuery,
    ): WeekIds? {
        val users = if (query.users.isEmpty()) emptyList() else userIds(connection, query.users).ifEmpty { return null }
        // ponytail: b: alone has no index (state ids only filter), so a rare block over a busy week scans that
        // week's ts index (~1.7 s per 10M rows); add an (old_state)/(new_state) index if staff do this often.
        val states = Materials(included(query) { stateIds(connection, it) }, stateIds(connection, query.exclude))
        return WeekIds(
            users,
            userIds(connection, query.excludeUsers),
            states,
            lazy {
                Materials(included(query) { itemIds(connection, it) }, itemIds(connection, query.exclude))
            },
        )
    }

    /** Dictionary ids of names or uuids (callers that only know the player's uuid); names never look like one. */
    private fun userIds(
        connection: Connection,
        users: List<String>,
    ): List<Int> {
        if (users.isEmpty()) return emptyList()
        val marks = marks(users.size)
        return select(connection, Sql("SELECT id FROM users WHERE name COLLATE NOCASE IN ($marks) OR uuid IN ($marks)", users + users)) {
            it.getInt(1)
        }
    }

    private fun included(
        query: LogQuery,
        ids: (List<String>) -> List<Int>,
    ): List<Int>? = if (query.include.isEmpty()) emptyList() else ids(query.include).ifEmpty { null }

    /** Every state of each block key: the bare key, or the key followed by `[properties]`. */
    private fun stateIds(
        connection: Connection,
        keys: List<String>,
    ): List<Int> {
        if (keys.isEmpty()) return emptyList()
        val where = keys.joinToString(" OR ") { "value = ? OR value GLOB ?" }
        return select(connection, Sql("SELECT id FROM states WHERE $where", keys.flatMap { listOf(it, "$it[[]*") })) { it.getInt(1) }
    }

    // ponytail: items are NBT blobs, so materials are read by decoding the week's whole item dictionary (small:
    // one row per distinct item); store the material key in a column if that dictionary grows large.
    private fun itemIds(
        connection: Connection,
        keys: List<String>,
    ): List<Int> {
        if (keys.isEmpty()) return emptyList()
        val wanted = keys.toSet()
        return select(connection, Sql("SELECT id, value FROM items", emptyList())) { it.getInt(1) to itemMaterial(it.getBytes(2)) }
            .filter { it.second in wanted }
            .map { it.first }
    }

    private fun itemMaterial(bytes: ByteArray): String = ItemCodec.decodeBlockNbt(bytes)?.getString("id").orEmpty()

    /** Null when this table cannot match: it knows none of the `a:` words, or none of the included materials. */
    private fun sql(
        shape: QueryShape,
        source: Source,
        query: LogQuery,
        ids: WeekIds,
        limit: Int,
        oldestFirst: Boolean = false,
    ): Sql? {
        val where = ArrayList<String>()
        val args = ArrayList<Any>()
        query.area?.let { area ->
            if (area.isBlock) {
                if (source.chunked) {
                    where += "t.chunk = ?"
                    args += Codecs.chunkOf(area.x.first, area.z.first)
                }
                where += "t.x = ? AND t.z = ? AND t.y = ?"
                args.addAll(listOf(area.x.first, area.z.first, area.y!!.first))
            } else {
                val chunksX = (area.x.first shr 4)..(area.x.last shr 4)
                val chunksZ = (area.z.first shr 4)..(area.z.last shr 4)
                if (source.chunked && chunksX.count().toLong() * chunksZ.count() <= MAX_CHUNKS) {
                    val chunks = chunksX.flatMap { cx -> chunksZ.map { cz -> Codecs.chunk(cx, cz) } }
                    where += "t.chunk IN (${marks(chunks.size)})"
                    args.addAll(chunks)
                }
                where += "t.x BETWEEN ? AND ? AND t.z BETWEEN ? AND ?"
                args.addAll(listOf(area.x.first, area.x.last, area.z.first, area.z.last))
                area.y?.let {
                    where += "t.y BETWEEN ? AND ?"
                    args.addAll(listOf(it.first, it.last))
                }
            }
        }
        if (ids.users.isNotEmpty()) {
            where += "t.user IN (${marks(ids.users.size)})"
            args.addAll(ids.users)
        }
        if (ids.excludedUsers.isNotEmpty()) {
            where += "t.user NOT IN (${marks(ids.excludedUsers.size)})"
            args.addAll(ids.excludedUsers)
        }
        if (query.tainted) {
            if (!source.table.taintable) return null
            // Written exactly as the partial index's WHERE, which INDEXED BY below then requires.
            where += "t.tainted > 0"
        }
        if (query.actions.isNotEmpty()) {
            val values = query.actions.flatMap { source.table.actions[it].orEmpty() }.distinct()
            if (values.isEmpty()) return null
            where += "${source.action} IN (${marks(values.size)})"
            args.addAll(values)
        } else if (source === block) {
            // Clicks answer only when `a:` names them, like chat; the inspector names every block word.
            where += "t.action <> ${BlockAction.CLICK.id}"
        }
        if (source.dictionary == Dictionary.NONE) {
            // Nothing here is a block or an item, so b: never matches; e: has nothing to exclude.
            if (query.include.isNotEmpty()) return null
        } else {
            val materials = ids.of(source)
            val include = materials.include ?: return null
            if (include.isNotEmpty()) {
                where += "${source.material} IN (${marks(include.size)})"
                args.addAll(include)
            }
            if (materials.exclude.isNotEmpty()) {
                where += "${source.material} NOT IN (${marks(materials.exclude.size)})"
                args.addAll(materials.exclude)
            }
        }
        if (query.rolledBack != null && !source.rollbackable) return null
        query.rolledBack?.let {
            where += "t.rolled_back = ?"
            args += if (it) 1 else 0
        }
        query.since?.let {
            where += "t.ts >= ?"
            args += it
        }
        query.until?.let {
            where += "t.ts <= ?"
            args += it
        }
        if (query.sentOnly) {
            if (source.table != Tables.message) return null
            where += "t.cancelled = 0"
        }
        val filter = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        val from =
            source.table.name.let {
                // Tainted rows are rare, so their partial index always wins; without the hint SQLite picks user_ts for u:.
                if (query.tainted) "$it t INDEXED BY ${it}_tainted" else "$it t"
            }
        // CROSS JOIN pins the event table as the outer loop, so its index drives both the filter and the order.
        val text =
            when (shape) {
                QueryShape.ROWS -> {
                    val select =
                        "SELECT t.id, t.ts, u.uuid, u.name, ${source.columns} FROM $from CROSS JOIN users u ON u.id = t.user " +
                            "${source.joins} $filter"
                    if (oldestFirst) {
                        "$select ORDER BY t.ts, t.id"
                    } else {
                        args += limit
                        "$select ORDER BY t.ts DESC, t.id DESC LIMIT ?"
                    }
                }

                QueryShape.COUNT -> {
                    "SELECT COUNT(*) FROM $from $filter"
                }

                QueryShape.SUM -> {
                    val groups =
                        "(SELECT t.user AS user, ${source.action} AS action, ${source.material} AS material, COUNT(*) AS n " +
                            "FROM $from $filter GROUP BY 1, 2, 3) g CROSS JOIN users u ON u.id = g.user"
                    when (source.dictionary) {
                        Dictionary.NONE -> "SELECT u.name, g.action, g.material, g.n FROM $groups"
                        Dictionary.ITEMS -> "SELECT u.name, g.action, m.value, g.n FROM $groups CROSS JOIN items m ON m.id = g.material"
                        Dictionary.STATES -> "SELECT u.name, g.action, m.value, g.n FROM $groups CROSS JOIN states m ON m.id = g.material"
                    }
                }
            }
        return Sql(text, args)
    }

    private fun actor(rs: ResultSet) = Actor(rs.getString(3).takeIf(String::isNotEmpty)?.let(UUID::fromString), rs.getString(4))

    private fun marks(count: Int) = List(count) { "?" }.joinToString()

    private fun <T> select(
        connection: Connection,
        sql: Sql,
        read: (ResultSet) -> T,
    ): List<T> =
        connection.prepareStatement(sql.text).use { statement ->
            sql.args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
        }
}
