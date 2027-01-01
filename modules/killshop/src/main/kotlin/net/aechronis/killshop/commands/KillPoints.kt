package net.aechronis.killshop.commands

import net.aechronis.killshop.KillShopPoints
import net.aechronis.utils.Command
import net.aechronis.vanilla.commands.PlayerTargets
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.command.builder.arguments.ArgumentType

class KillPoints : Command("killpoints", "vanilla.admin") {
    private val playerArg = PlayerTargets.argument()
    private val amountArg = ArgumentType.Integer("amount").min(1).max(100_000)

    init {
        setSenderDefaultExecutor { sender, _ ->
            sender.sendMessage(Component.text("Usage: /killpoints give <player> <amount>", NamedTextColor.LIGHT_PURPLE))
        }

        addSenderSyntax({ sender, context ->
            val targets = PlayerTargets.resolve(context[playerArg], MinecraftServer.getConnectionManager().onlinePlayers)
            if (targets == null) {
                sender.sendMessage(Component.text("Player not found: ${context[playerArg]}", NamedTextColor.RED))
                return@addSenderSyntax
            }
            val amount = context[amountArg]
            targets.forEach { target ->
                val total = (KillShopPoints.balance(target).toLong() + amount).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                KillShopPoints.setBalance(target, total)
                target.sendMessage(Component.text("You were given $amount kill points. Total: $total", NamedTextColor.LIGHT_PURPLE))
            }
            sender.sendMessage(Component.text("Gave $amount kill points to ${targets.size} player(s)", NamedTextColor.LIGHT_PURPLE))
        }, ArgumentType.Literal("give"), playerArg, amountArg)
    }
}
