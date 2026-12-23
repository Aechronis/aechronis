package net.aechronis.server.commands

import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModulePermissions
import net.aechronis.server.world.ThrottledFluids
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.command.builder.Command
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.entity.Player

/** Turns water flow on or off at runtime, for when it lags. Resets to on at restart. */
class FluidsCommand : Command("fluids") {
    init {
        ModulePermissions.register(PERMISSION)
        val state = ArgumentType.Word("state").from("on", "off")
        setCondition { sender, _ -> sender !is Player || sender.hasPermission(PERMISSION) }
        setDefaultExecutor { sender, _ ->
            sender.sendMessage(Component.text("Fluid flow is ${label(ThrottledFluids.enabled)}. Use /fluids <on|off>"))
        }
        addSyntax({ sender, context ->
            ThrottledFluids.enabled = context.get(state) == "on"
            sender.sendMessage(Component.text("Fluid flow ${label(ThrottledFluids.enabled)}", NamedTextColor.GREEN))
        }, state)
    }

    private fun label(on: Boolean) = if (on) "on" else "off"

    private companion object {
        const val PERMISSION = "server.fluids"
    }
}
