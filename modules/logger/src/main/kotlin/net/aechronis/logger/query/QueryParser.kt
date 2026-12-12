package net.aechronis.logger.query

import net.aechronis.logger.model.Area
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.params.ParamManager
import net.aechronis.logger.storage.Tables
import net.minestom.server.instance.block.Block
import net.minestom.server.item.Material

/** A parsed `/logger lookup`: the filter, what to show, and the tokens as typed for the header. */
data class Lookup(
    val query: LogQuery,
    val mode: Mode,
    val summary: String,
) {
    enum class Mode { ROWS, COUNT, SUM }
}

/** Turns lookup tokens (`u: t: r: cr: a: b:/i: e:` and `#count #sum #global`) into a [Lookup]. */
object QueryParser {
    val flags = listOf("#count", "#sum", "#global")

    /** `a:tainted` is no table's action: it narrows every table with a `tainted` column, alone or with other words. */
    const val TAINTED = "tainted"

    /** Every word `a:` accepts: whatever some table descriptor answers, plus [TAINTED]. */
    val actions: Set<String> get() = Tables.actionWords + TAINTED

    /** Throws [IllegalArgumentException] with a message for the player. [x]/[y]/[z] center `r:` and `cr:`. */
    fun parse(
        tokens: List<String>,
        x: Int,
        y: Int,
        z: Int,
    ): Lookup {
        val typed = tokens.filter(String::isNotBlank)
        val (flagTokens, params) = typed.partition { it.startsWith('#') }
        val given = flagTokens.map(String::lowercase).toSet()
        given.firstOrNull { it !in flags }?.let { throw IllegalArgumentException("Unknown flag: $it") }
        require(!("#count" in given && "#sum" in given)) { "#count and #sum cannot be combined" }

        val values = ParamManager.values(params.toTypedArray())
        values.actions.firstOrNull { it !in actions }?.let { throw IllegalArgumentException("Unknown action: '$it'") }
        (values.include + values.exclude)
            .firstOrNull { Block.fromKey(it) == null && Material.fromKey(it) == null }
            ?.let { throw IllegalArgumentException("Unknown block or item: '$it'") }

        val global = values.global || "#global" in given
        val area =
            when {
                global -> null
                values.radius != null -> Area.around(x, y, z, values.radius)
                values.chunkRadius != null -> Area.chunks(x, z, values.chunkRadius)
                else -> null
            }
        val mode =
            when {
                "#count" in given -> Lookup.Mode.COUNT
                "#sum" in given -> Lookup.Mode.SUM
                else -> Lookup.Mode.ROWS
            }
        val query =
            LogQuery(
                users = values.users,
                since = values.since,
                until = values.until,
                area = area,
                actions = values.actions.toSet() - TAINTED,
                include = values.include,
                exclude = values.exclude,
                tainted = TAINTED in values.actions,
                excludeUsers = values.excludeUsers,
            )
        return Lookup(query, mode, typed.joinToString(" ").ifEmpty { "everything" })
    }
}
