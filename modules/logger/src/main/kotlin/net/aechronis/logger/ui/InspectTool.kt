package net.aechronis.logger.ui

import net.aechronis.logger.Logger
import net.aechronis.logger.model.Area
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.storage.Tables
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.entity.Player

object InspectTool {
    private const val LIMIT = 200

    /** Block history of one exact position, newest first. */
    fun blocks(
        player: Player,
        x: Int,
        y: Int,
        z: Int,
    ) = show(player, "$x,$y,$z", LogQuery(area = Area.block(x, y, z), actions = Tables.block.actions.keys))

    /** Deposits and withdrawals of the container at one position, newest first. */
    fun container(
        player: Player,
        x: Int,
        y: Int,
        z: Int,
    ) = show(player, "container $x,$y,$z", LogQuery(area = Area.block(x, y, z), actions = setOf("container")))

    private fun show(
        player: Player,
        title: String,
        query: LogQuery,
    ) {
        val began = System.nanoTime()
        Logger.store.query(query, LIMIT + 1).whenComplete { rows, error ->
            if (error != null) {
                println("[Logger] inspect lookup failed: $error")
                player.sendMessage(Component.text("[Logger] lookup failed", NamedTextColor.RED))
                return@whenComplete
            }
            val millis = (System.nanoTime() - began) / 1_000_000
            val count = if (rows.size > LIMIT) "$LIMIT+" else rows.size.toString()
            PageView.send(player, title, rows.take(LIMIT).map { LogFormat.row(it, showLocation = false) }, count, millis)
        }
    }
}
