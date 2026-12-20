package net.aechronis.nodes.commands

import net.aechronis.nodes.Message
import net.aechronis.nodes.objects.NodesCommand
import net.aechronis.nodes.utils.ChatColor
import net.minestom.server.command.CommandSender

class NodesAdminCommand : NodesCommand("nodesadmin", "nodes.admin", "nda") {
    init {
        setSenderDefaultExecutor { sender, context ->
            printNodesAdminHelp(sender)
        }

        addSubcommand(NodesAdminHelpCommand())
        addSubcommand(NodesAdminWarCommand())
        addSubcommand(NodesAdminTownCommand())
        addSubcommand(NodesAdminNationCommand())
        addSubcommand(NodesAdminResidentCommand())
        addSubcommand(NodesAdminBuildingCommand())
        addSubcommand(NodesAdminTrainsCommand())
        addSubcommand(NodesAdminTeleportCommand())
        addSubcommand(NodesAdminTerritoryCommand())
        addSubcommand(NodesAdminSaveCommand())
        addSubcommand(NodesAdminLoadCommand())
        addSubcommand(NodesAdminRunIncomeCommand())
        addSubcommand(NodesAdminWarzoneCommand())
        addSubcommand(NodesAdminOutpostCommand())
    }
}

class NodesAdminHelpCommand : NodesCommand("help", "nodes.admin") {
    init {
        setSenderDefaultExecutor { sender, context ->
            printNodesAdminHelp(sender)
        }
    }
}

private fun printNodesAdminHelp(sender: CommandSender) {
    Message.print(sender, "[Nodes] Admin commands:")
    Message.print(sender, "/nodesadmin war${ChatColor.WHITE}: Enable/disable war")
    Message.print(sender, "/nodesadmin warzone${ChatColor.WHITE}: Manage warzones")
    Message.print(sender, "/nodesadmin town${ChatColor.WHITE}: Manage towns (see \"/nodesadmin town\")")
    Message.print(sender, "/nodesadmin nation${ChatColor.WHITE}: Manage nations (see \"/nodesadmin nation\")")
    Message.print(sender, "/nodesadmin resident${ChatColor.WHITE}: Manage resident cooldowns")
    Message.print(sender, "/nodesadmin building${ChatColor.WHITE}: Manage buildings (see \"/nodesadmin building\")")
    Message.print(sender, "/nda trains${ChatColor.WHITE}: Manage train stations")
    Message.print(sender, "/nda teleport <territory-id>${ChatColor.WHITE}: Teleport to a territory's core chunk")
    Message.print(sender, "/nda territory reasorce <remove|add> <territory-id> <reasorce-node>${ChatColor.WHITE}: Add or remove a territory resource node")
    Message.print(sender, "/nodesadmin save${ChatColor.WHITE}: Force save world")
    Message.print(sender, "/nodesadmin load${ChatColor.WHITE}: Force load world")
    Message.print(sender, "/nodesadmin runincome${ChatColor.WHITE}: Runs income for all towns")
    Message.print(sender, "/nodesadmin resident removecooldown <player-names>${ChatColor.WHITE}: Clear town-join cooldowns")
    Message.print(sender, "/nda resident leavepenalty <allow|deny>${ChatColor.WHITE}: Toggle the global town-leave cooldown")
}
