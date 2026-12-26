package net.aechronis.whitelist.listeners

import net.aechronis.whitelist.managers.Whitelist
import net.minestom.server.event.player.AsyncPlayerPreLoginEvent

object WhitelistListener {
    fun onPreLogin(event: AsyncPlayerPreLoginEvent) {
        if (!Whitelist.enabled) return
        val profile = event.gameProfile
        if (Whitelist.admits(profile.uuid(), profile.name())) return

        event.connection.kick(Whitelist.denial())
    }
}
