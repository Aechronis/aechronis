package net.aechronis.logger.storage

import net.aechronis.logger.model.Activity
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockChange
import net.aechronis.logger.model.ContainerChange
import net.aechronis.logger.model.ItemAction
import net.aechronis.logger.model.ItemTransfer
import net.aechronis.logger.model.LogEvent
import net.aechronis.logger.model.Message
import net.aechronis.logger.model.MessageKind
import net.aechronis.logger.model.Session
import net.aechronis.logger.model.SessionAction
import net.aechronis.logger.model.Snapshot
import net.aechronis.logger.model.StoredEnum
import net.aechronis.logger.utils.ItemCodec
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack

/** Dictionary ids of the week file a row is written to. Only the writer thread resolves ids. */
internal interface Dictionaries {
    fun user(actor: Actor): Int

    fun state(block: Block): Int

    fun item(item: ItemStack): Int

    /** 0 for an unmarked stack (or none), else the id of its origin in this week's `origins`, first seen at [ts]. */
    fun origin(
        item: ItemStack?,
        ts: Long,
    ): Int
}

/**
 * One event table: its DDL, indexes and how an event becomes a row. [actions] maps each `a:` word the
 * table answers to the values of its `action` column it keeps, so a new table plugs into lookups by
 * declaring its words here; the parser never changes.
 */
internal class Table<E : LogEvent>(
    val name: String,
    val type: Class<E>,
    private val columns: List<String>,
    private val indexes: List<String>,
    val actions: Map<String, List<Any>> = emptyMap(),
    private val values: (E, Dictionaries) -> Array<Any?>,
) {
    /** Has a `tainted` column: 0, or the `origins` id of a staff-made stack the row moved. */
    val taintable = columns.any { it.startsWith("tainted ") }

    private val insertColumns =
        columns.flatMap { it.split(", ") }.map { it.substringBefore(' ') }.filter { it != "rolled_back" }

    val insertSql = "INSERT INTO $name(${insertColumns.joinToString()}) VALUES (${insertColumns.joinToString { "?" }})"

    val ddl: List<String>
        get() =
            listOf("CREATE TABLE IF NOT EXISTS $name (id INTEGER PRIMARY KEY, ${columns.joinToString()})") +
                indexes.map { "CREATE INDEX IF NOT EXISTS ${name}_${it.replace(",", "_")} ON $name($it)" } +
                // Tainted rows are rare, so a global `a:tainted` reads this tiny index instead of scanning the table.
                listOfNotNull("CREATE INDEX IF NOT EXISTS ${name}_tainted ON $name(ts) WHERE tainted > 0".takeIf { taintable })

    @Suppress("UNCHECKED_CAST")
    fun row(
        event: LogEvent,
        dictionaries: Dictionaries,
    ): Array<Any?> = values(event as E, dictionaries)
}

internal object Tables {
    /** Stored in each week file's `user_version`. Bump with a migration in [migrations] when the schema changes. */
    const val SCHEMA_VERSION = 2

    private const val TAINTED = "tainted INTEGER NOT NULL DEFAULT 0"

    private const val POS = "x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL"

    private fun actions(vararg words: Pair<String, List<StoredEnum>>): Map<String, List<Any>> =
        words.associate { (word, values) -> word to values.map(StoredEnum::id) }

    val block =
        Table(
            "block",
            BlockChange::class.java,
            listOf(
                "ts INTEGER NOT NULL",
                "user INTEGER NOT NULL",
                "chunk INTEGER NOT NULL",
                POS,
                "old_state INTEGER NOT NULL",
                "new_state INTEGER NOT NULL",
                "old_nbt BLOB",
                "new_nbt BLOB",
                "action INTEGER NOT NULL",
                "rolled_back INTEGER NOT NULL DEFAULT 0",
                TAINTED,
            ),
            listOf("chunk,x,z,y,ts", "user,ts", "ts"),
            actions(
                "block" to listOf(BlockAction.BREAK, BlockAction.PLACE, BlockAction.WORLDEDIT),
                "+block" to listOf(BlockAction.PLACE),
                "-block" to listOf(BlockAction.BREAK),
                "place" to listOf(BlockAction.PLACE),
                "break" to listOf(BlockAction.BREAK),
                "worldedit" to listOf(BlockAction.WORLDEDIT),
                "explosion" to listOf(BlockAction.EXPLODE),
                "regen" to listOf(BlockAction.REGEN),
                "click" to listOf(BlockAction.CLICK),
            ),
        ) { e, d ->
            arrayOf(
                e.ts,
                d.user(e.actor),
                Codecs.chunkOf(e.x, e.z),
                e.x,
                e.y,
                e.z,
                d.state(e.old),
                d.state(e.new),
                Codecs.pack(ItemCodec.encodeBlockNbt(e.old.nbt())),
                Codecs.pack(ItemCodec.encodeBlockNbt(e.new.nbt())),
                e.action.id,
                d.origin(e.hand, e.ts),
            )
        }

    val container =
        Table(
            "container",
            ContainerChange::class.java,
            listOf(
                "ts INTEGER NOT NULL",
                "user INTEGER NOT NULL",
                "chunk INTEGER NOT NULL",
                POS,
                "item INTEGER NOT NULL",
                "amount INTEGER NOT NULL",
                "rolled_back INTEGER NOT NULL DEFAULT 0",
                TAINTED,
            ),
            listOf("chunk,x,z,y,ts", "user,ts", "ts"),
            // The container table has no action column; lookups compare `amount > 0` (1 = deposit, 0 = withdrawal).
            mapOf("container" to listOf(0, 1), "+container" to listOf(1), "-container" to listOf(0)),
        ) { e, d ->
            arrayOf(
                e.ts,
                d.user(e.actor),
                Codecs.chunkOf(e.x, e.z),
                e.x,
                e.y,
                e.z,
                d.item(e.item),
                e.amount,
                d.origin(e.item, e.ts),
            )
        }

    val item =
        Table(
            "item",
            ItemTransfer::class.java,
            listOf(
                "ts INTEGER NOT NULL",
                "user INTEGER NOT NULL",
                "chunk INTEGER NOT NULL",
                POS,
                "item INTEGER NOT NULL",
                "amount INTEGER NOT NULL",
                "action INTEGER NOT NULL",
                TAINTED,
            ),
            listOf("user,ts", "chunk,ts", "ts"),
            actions(
                "item" to ItemAction.entries,
                "creative" to listOf(ItemAction.CREATIVE_TAKE, ItemAction.CREATIVE_REMOVE),
                "drop" to listOf(ItemAction.DROP, ItemAction.DEATH_DROP),
                "pickup" to listOf(ItemAction.PICKUP),
            ),
        ) { e, d ->
            arrayOf(
                e.ts,
                d.user(e.actor),
                Codecs.chunkOf(e.x, e.z),
                e.x,
                e.y,
                e.z,
                d.item(e.item),
                e.amount,
                e.action.id,
                d.origin(e.item, e.ts),
            )
        }

    val message =
        Table(
            "message",
            Message::class.java,
            listOf(
                "ts INTEGER NOT NULL",
                "user INTEGER NOT NULL",
                POS,
                "kind INTEGER NOT NULL",
                "text TEXT NOT NULL",
                "cancelled INTEGER NOT NULL",
            ),
            listOf("user,ts", "ts"),
            actions("chat" to listOf(MessageKind.CHAT), "command" to listOf(MessageKind.COMMAND, MessageKind.CONSOLE)),
        ) { e, d -> arrayOf(e.ts, d.user(e.actor), e.x, e.y, e.z, e.kind.id, e.text, if (e.cancelled) 1 else 0) }

    val session =
        Table(
            "session",
            Session::class.java,
            listOf("ts INTEGER NOT NULL", "user INTEGER NOT NULL", POS, "action INTEGER NOT NULL", "ip TEXT"),
            listOf("user,ts", "ts"),
            actions("session" to SessionAction.entries),
        ) { e, d -> arrayOf(e.ts, d.user(e.actor), e.x, e.y, e.z, e.action.id, e.ip) }

    val activity =
        Table(
            "activity",
            Activity::class.java,
            listOf(
                "ts INTEGER NOT NULL",
                "user INTEGER NOT NULL",
                "target_user INTEGER",
                "chunk INTEGER NOT NULL",
                POS,
                "kind TEXT NOT NULL",
                "target TEXT NOT NULL",
                "detail TEXT NOT NULL",
            ),
            listOf("user,ts", "target_user,ts", "chunk,ts", "ts"),
            // Activity has no action column; `a:` compares its free-text kind.
            mapOf(
                "kill" to listOf("kill"),
                "vehicle" to listOf("vehicle_place", "vehicle_pickup", "vehicle_destroy"),
                "explosion" to listOf("explosion"),
                // Staff and economy actions, from the logger itself and other modules (utils logActivity).
                "gamemode" to listOf("gamemode"),
                "staffmode" to listOf("staffmode"),
                "vanish" to listOf("vanish"),
                "invsee" to listOf("invsee"),
                "bypass" to listOf("bypass"),
                "economy" to listOf("economy"),
                "rollback" to listOf("rollback"),
                "punish" to listOf("punish"),
                "staff" to listOf("gamemode", "staffmode", "vanish", "invsee", "bypass", "economy", "rollback", "punish"),
            ),
        ) { e, d ->
            arrayOf(
                e.ts,
                d.user(e.actor),
                e.targetActor?.let(d::user),
                Codecs.chunkOf(e.x, e.z),
                e.x,
                e.y,
                e.z,
                e.kind,
                e.target,
                e.detail,
            )
        }

    val snapshot =
        Table(
            "inventory_snapshot",
            Snapshot::class.java,
            listOf("ts INTEGER NOT NULL", "user INTEGER NOT NULL", "action INTEGER NOT NULL", "data BLOB NOT NULL"),
            listOf("user,ts"),
        ) { e, d -> arrayOf(e.ts, d.user(e.actor), e.action.id, Codecs.pack(e.data)) }

    val all: List<Table<*>> = listOf(block, container, item, message, session, activity, snapshot)

    private val byType: Map<Class<*>, Table<*>> = all.associateBy { it.type }

    fun of(event: LogEvent): Table<*> = byType.getValue(event.javaClass)

    /** Every `a:` word some table answers. */
    val actionWords: Set<String> get() = all.flatMapTo(sortedSetOf()) { it.actions.keys }

    private val dictionaryDdl =
        listOf(
            "CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY, uuid TEXT NOT NULL, name TEXT NOT NULL, UNIQUE(uuid, name))",
            "CREATE INDEX IF NOT EXISTS users_name ON users(name COLLATE NOCASE)",
            "CREATE TABLE IF NOT EXISTS states (id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE)",
            "CREATE TABLE IF NOT EXISTS items (id INTEGER PRIMARY KEY, hash INTEGER NOT NULL, value BLOB NOT NULL)",
            "CREATE INDEX IF NOT EXISTS items_hash ON items(hash)",
            // Who made a staff-made stack and through what, with the first row this week that moved one (the mark
            // has no time); `tainted` columns point here.
            "CREATE TABLE IF NOT EXISTS origins (id INTEGER PRIMARY KEY, source TEXT NOT NULL, user INTEGER NOT NULL, " +
                "ts INTEGER NOT NULL, UNIQUE(source, user))",
        )

    private const val TIME = "datetime(t.ts / 1000, 'unixepoch') AS time, u.name AS user"

    /** Name-joined views so a week file is readable with the plain `sqlite3` CLI. */
    private val views =
        listOf(
            """CREATE VIEW IF NOT EXISTS v_block AS SELECT t.id, $TIME, t.x, t.y, t.z, o.value AS old_state,
               n.value AS new_state, t.action, t.rolled_back FROM block t JOIN users u ON u.id = t.user
               JOIN states o ON o.id = t.old_state JOIN states n ON n.id = t.new_state""",
            """CREATE VIEW IF NOT EXISTS v_container AS SELECT t.id, $TIME, t.x, t.y, t.z, t.item, t.amount,
               t.rolled_back FROM container t JOIN users u ON u.id = t.user""",
            """CREATE VIEW IF NOT EXISTS v_item AS SELECT t.id, $TIME, t.x, t.y, t.z, t.item, t.amount, t.action
               FROM item t JOIN users u ON u.id = t.user""",
            """CREATE VIEW IF NOT EXISTS v_message AS SELECT t.id, $TIME, t.kind, t.text, t.cancelled
               FROM message t JOIN users u ON u.id = t.user""",
            """CREATE VIEW IF NOT EXISTS v_session AS SELECT t.id, $TIME, t.action, t.ip, t.x, t.y, t.z
               FROM session t JOIN users u ON u.id = t.user""",
            """CREATE VIEW IF NOT EXISTS v_activity AS SELECT t.id, $TIME, tu.name AS target_user, t.kind, t.target,
               t.detail, t.x, t.y, t.z FROM activity t JOIN users u ON u.id = t.user
               LEFT JOIN users tu ON tu.id = t.target_user""",
        )

    val ddl: List<String> get() = dictionaryDdl + all.flatMap { it.ddl } + views

    /**
     * What turns a file of schema `n - 1` into schema `n`, by `n`. [ddl] runs after them, so new tables
     * and indexes need no entry; only changes to existing tables do.
     */
    val migrations: Map<Int, List<String>> =
        mapOf(2 to all.filter { it.taintable }.map { "ALTER TABLE ${it.name} ADD COLUMN $TAINTED" })
}
