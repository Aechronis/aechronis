package net.aechronis.punishments

import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.entity.Player

/** `/evidence <record> <link>` adds a clip link to a punishment after the fact. */
object Evidence {
    class EvidenceCommand : Command("evidence", PunishPerms.CHAT) {
        // Jr. mods add evidence too, so either punish node works.
        override fun hasPermission(
            player: Player,
            permission: String?,
        ): Boolean = PunishPerms.canOpenMenu(player.uuid)

        init {
            setSenderDefaultExecutor { sender, _ -> sender.sendMessage(Component.text("/evidence <record> <link>", NamedTextColor.GOLD)) }
            val record = ArgumentType.Long("record")
            val link = ArgumentType.Word("link")
            addSenderSyntax({ sender, context ->
                val url = context[link]
                if (!url.startsWith("https://") && !url.startsWith("http://")) {
                    sender.sendMessage(Component.text("Evidence must be a link, like a Medal clip.", NamedTextColor.RED))
                    return@addSenderSyntax
                }
                async {
                    val id = context[record]
                    val target = Punishments.record(id)
                    // Chat-only staff may only add evidence to chat punishments.
                    val nodes = target?.infraction?.category?.permissions ?: listOf(PunishPerms.PUNISH)
                    if (target == null) {
                        sender.sendMessage(Component.text("Record #$id doesn't exist.", NamedTextColor.RED))
                    } else if (!PunishPerms.any((sender as? Player)?.uuid, nodes)) {
                        sender.sendMessage(Component.text("You can't add evidence to that punishment.", NamedTextColor.RED))
                    } else {
                        Punishments.addEvidence(id, url)
                        sender.sendMessage(Component.text("Added the link to record #$id.", NamedTextColor.GOLD))
                    }
                }
            }, record, link)
        }
    }
}
