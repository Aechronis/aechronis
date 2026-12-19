package net.aechronis.xaero

import net.aechronis.server.hasPermission
import net.aechronis.server.modules.AechronisModule
import net.aechronis.server.modules.ModuleContext
import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.minestom.server.entity.Player
import net.minestom.server.event.player.PlayerPluginMessageEvent
import net.minestom.server.event.player.PlayerRespawnEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import java.io.ByteArrayOutputStream

/** Fair play for Xaero's Minimap/World Map: turns off entity radar and cave mode unless the player has the bypass. */
class XaeroModule : AechronisModule {
    override val id = "xaero"

    override fun initialize(context: ModuleContext) {
        // Xaero keeps the rules per client level, so push them again after every join, instance change and death respawn.
        context.addListener(PlayerSpawnEvent::class.java) { push(it.player) }
        context.addListener(PlayerRespawnEvent::class.java) { push(it.player) }
        context.addListener(PlayerPluginMessageEvent::class.java) { event ->
            when (event.identifier) {
                MINIMAP, WORLD_MAP -> sendSettings(event.player)
                LIB -> sendHandshake(event.player)
            }
        }
    }

    private fun push(player: Player) {
        sendHandshake(player)
        sendSettings(player)
    }

    private fun sendHandshake(player: Player) {
        val handshake = byteArrayOf(1, 0, 0, 0, 2)
        player.sendPluginMessage(MINIMAP, handshake)
        player.sendPluginMessage(WORLD_MAP, handshake)
    }

    private fun sendSettings(player: Player) {
        val allowed = player.hasPermission(BYPASS)
        val tag =
            CompoundBinaryTag
                .builder()
                .putBoolean("cm", allowed)
                .putBoolean("ncm", allowed)
                .putBoolean("r", allowed)
                .build()
        val out = ByteArrayOutputStream()
        out.write(4)
        // Clients before 1.20.2 read network NBT with a named root.
        if (player.playerConnection.protocolVersion < NAMELESS_NBT_PROTOCOL) {
            BinaryTagIO.writer().write(tag, out)
        } else {
            BinaryTagIO.writer().writeNameless(tag, out)
        }
        val bytes = out.toByteArray()
        player.sendPluginMessage(MINIMAP, bytes)
        player.sendPluginMessage(WORLD_MAP, bytes)
    }

    private companion object {
        const val MINIMAP = "xaerominimap:main"
        const val WORLD_MAP = "xaeroworldmap:main"
        const val LIB = "xaerolib:main"
        const val BYPASS = "aechronis.xaero.bypass"
        const val NAMELESS_NBT_PROTOCOL = 764
    }
}
