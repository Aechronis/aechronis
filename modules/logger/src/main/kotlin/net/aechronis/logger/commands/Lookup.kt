package net.aechronis.logger.commands

import net.aechronis.logger.Logger
import net.aechronis.logger.params.LookupSuggestions
import net.aechronis.logger.query.Lookup
import net.aechronis.logger.query.QueryParser
import net.aechronis.logger.query.StaffUnavailableException
import net.aechronis.logger.ui.LogFormat
import net.aechronis.logger.ui.PageView
import net.aechronis.server.Server
import net.aechronis.server.hasPermission
import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.Player
import java.util.concurrent.CompletableFuture

const val LOOKUP_USAGE =
    "Usage: /logger lookup u:<user> t:<time> r:<radius> cr:<chunks> a:<action> b:<blocks> e:<exclude> [#count] [#sum] [#global]"

/** Rows a lookup keeps; the header shows `2000+` when there are more. */
private const val CAP = 2000

private const val NEAR_RADIUS = 5

/** Parses [tokens] around the player, runs the lookup off-thread and pages the result. */
private fun lookup(
    player: Player,
    tokens: List<String>,
) {
    val position = player.position
    val lookup =
        try {
            QueryParser.parse(tokens, position.blockX(), position.blockY(), position.blockZ())
        } catch (error: IllegalArgumentException) {
            player.sendMessage(Component.text(error.message ?: "Invalid lookup", NamedTextColor.RED))
            player.sendMessage(Component.text(LOOKUP_USAGE, NamedTextColor.GRAY))
            return
        }
    val began = System.nanoTime()

    fun <T> CompletableFuture<T>.show(display: (T, Long) -> Unit) =
        whenComplete { value, error ->
            if (error != null) {
                println("[Logger] lookup failed: $error")
                val staff = generateSequence(error) { it.cause }.firstOrNull { it is StaffUnavailableException }
                player.sendMessage(Component.text("[Logger] lookup failed${staff?.let { ": ${it.message}" } ?: ""}", NamedTextColor.RED))
            } else {
                display(value, (System.nanoTime() - began) / 1_000_000)
            }
        }
    when (lookup.mode) {
        Lookup.Mode.ROWS -> {
            Logger.store.query(lookup.query, CAP + 1).show { rows, millis ->
                val count = if (rows.size > CAP) "$CAP+" else rows.size.toString()
                val showIp = player.hasPermission("logger.ip")
                val lines = rows.take(CAP).map { LogFormat.row(it, showLocation = true, showIp = showIp) }
                PageView.send(player, lookup.summary, lines, count, millis)
            }
        }

        Lookup.Mode.COUNT -> {
            Logger.store.count(lookup.query).show { count, millis ->
                player.sendMessage(
                    Component
                        .text("[Logger] ", NamedTextColor.GOLD)
                        .append(Component.text(lookup.summary, NamedTextColor.YELLOW))
                        .append(Component.text(" · $count rows · $millis ms", NamedTextColor.GRAY)),
                )
            }
        }

        Lookup.Mode.SUM -> {
            Logger.store.sum(lookup.query).show { groups, millis ->
                val title = "${lookup.summary} (sum of ${groups.sumOf { it.count }} rows)"
                PageView.send(player, title, groups.map(LogFormat::sum), millis = millis)
            }
        }
    }
}

private fun paramsArgument() =
    ArgumentType.StringArray("params").setSuggestionCallback { _, _, suggestion ->
        LookupSuggestions.suggest(suggestion, QueryParser.actions, QueryParser.flags)
    }

class LoggerLookupCommand : Command("lookup", "logger.lookup", "l") {
    init {
        setSenderDefaultExecutor { sender, _ -> sender.sendMessage(Component.text(LOOKUP_USAGE, NamedTextColor.GOLD)) }
        val params = paramsArgument()
        addSyntax({ sender: Player, context -> lookup(sender, context.get(params).toList()) }, params)
    }
}

/** `/logger near [r]`: everything within r blocks (default 5). */
class Near : Command("near", "logger.lookup") {
    init {
        setDefaultExecutor { player, _ -> lookup(player, listOf("r:$NEAR_RADIUS")) }
        val radius = ArgumentType.Integer("radius").between(0, 512)
        addSyntax({ sender: Player, context -> lookup(sender, listOf("r:${context.get(radius)}")) }, radius)
    }
}

/** `/logger tp x y z`: the click target of lookup lines. Logged coordinates are always in the main world. */
class Tp : Command("tp", "logger.lookup") {
    init {
        val x = ArgumentType.Integer("x")
        val y = ArgumentType.Integer("y")
        val z = ArgumentType.Integer("z")
        addSyntax({ sender: Player, context ->
            val look = sender.position
            val target = Pos(context.get(x) + 0.5, context.get(y).toDouble(), context.get(z) + 0.5, look.yaw, look.pitch)
            val world = MinecraftServer.getInstanceManager().getInstance(Server.primaryWorldInstanceId)
            if (world == null || sender.instance == world) sender.teleport(target) else sender.setInstance(world, target)
        }, x, y, z)
    }
}
