package net.aechronis.portable.commands

import net.aechronis.combat.managers.CombatTags
import net.aechronis.utils.Command
import net.aechronis.vanilla.managers.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.entity.Player

class EnderChest : Command("ec", "portable.ec") {
    init {
        setDefaultExecutor { player: Player, _ ->
            if (CombatTags.isInCombat(player)) {
                player.sendMessage(Component.text("You can't use /ec while in combat.", NamedTextColor.RED))
                return@setDefaultExecutor
            }
            Commands.openEnderChest(player, player)
        }
    }
}
