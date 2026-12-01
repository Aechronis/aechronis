package net.aechronis.logger.listeners

import net.aechronis.logger.Logger
import net.aechronis.logger.objects.FeatureLogEntry
import net.aechronis.logger.utils.LogMetadata
import net.aechronis.punishments.ChatLine
import net.aechronis.punishments.Punishments
import net.aechronis.server.modules.ModuleEvents
import net.minestom.server.MinecraftServer
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.PlayerChatEvent
import java.util.UUID

/** Records every chat message that went out, and lets the punishments module read a player's chat for evidence. */
object ChatListener {
    private var node: EventNode<*>? = null

    fun init() {
        close()
        // After the other modules, so muted and frozen players' cancelled messages aren't logged.
        val chatNode = EventNode.all("logger-chat").setPriority(100)
        chatNode.addListener(PlayerChatEvent::class.java, ::record)
        ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), chatNode)
        node = chatNode
        Punishments.chatLookup = ::lookup
    }

    fun close() {
        Punishments.chatLookup = null
        node?.let {
            MinecraftServer.getGlobalEventHandler().removeChild(it)
            node = null
        }
    }

    private fun record(event: PlayerChatEvent) {
        if (event.isCancelled) return
        val player = event.player
        Logger.log(
            FeatureLogEntry(
                timestamp = System.currentTimeMillis(),
                playerUuid = player.uuid,
                playerName = player.username,
                source = LogMetadata.CHAT,
                action = "message",
                summary = event.rawMessage,
            ),
        )
    }

    private fun lookup(
        uuid: UUID,
        since: Long,
    ): List<ChatLine> = Logger.featureLog.chatSince(uuid, since).map { ChatLine(it.timestamp, it.summary) }
}
