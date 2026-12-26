package net.aechronis.whitelist

import net.aechronis.server.modules.AechronisModule
import net.aechronis.server.modules.ModuleCommands
import net.aechronis.server.modules.ModuleContext
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.whitelist.listeners.WhitelistListener
import net.aechronis.whitelist.managers.LeaderLaunch
import net.aechronis.whitelist.managers.Whitelist
import net.minestom.server.MinecraftServer
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.AsyncPlayerPreLoginEvent
import java.nio.file.Path
import net.aechronis.whitelist.commands.Whitelist as WhitelistCommand

class WhitelistModule : AechronisModule {
    override val id = "whitelist"
    override val dependencies = setOf("utils", "vanilla")

    override fun initialize(context: ModuleContext) {
        Whitelist.init(Path.of("whitelist", "whitelist.json"))
        LeaderLaunch.init(Path.of("whitelist", "leader-launch.json"))
        // LuckPerms loads the player's data in this same event at priority 0; checking earlier always denies the bypass.
        ModuleEvents.addChild(
            MinecraftServer.getGlobalEventHandler(),
            EventNode.all("whitelist").setPriority(1).addListener(AsyncPlayerPreLoginEvent::class.java, WhitelistListener::onPreLogin),
        )
        ModuleCommands.register(WhitelistCommand())
    }
}
