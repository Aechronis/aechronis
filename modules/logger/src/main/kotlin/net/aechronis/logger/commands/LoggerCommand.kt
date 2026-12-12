package net.aechronis.logger.commands

import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor

class LoggerCommand : Command("logger", null, "lo", "co") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            sender.sendMessage(
                Component.text(
                    "Usage: /logger inspect | lookup | near | page | tp | snapshot | rollback | restore | restorechunk | undo | redo |" +
                        " safety | recover | status",
                    NamedTextColor.GOLD,
                ),
            )
        }
        addSubcommand(LoggerInspectCommand())
        addSubcommand(LoggerLookupCommand())
        addSubcommand(Near())
        addSubcommand(Page())
        addSubcommand(Tp())
        addSubcommand(Snapshot())
        addSubcommand(Rollback())
        addSubcommand(Restore())
        addSubcommand(RestoreChunk())
        addSubcommand(Undo())
        addSubcommand(Redo())
        addSubcommand(Safety())
        addSubcommand(Recover())
        addSubcommand(Status())
        if (System.getProperty("aechronis.dev.offlineAuth") == "true") addSubcommand(Debug())
    }
}
