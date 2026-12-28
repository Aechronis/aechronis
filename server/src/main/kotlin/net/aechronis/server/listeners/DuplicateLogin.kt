package net.aechronis.server.listeners

import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent
import net.minestom.server.event.player.AsyncPlayerPreLoginEvent
import net.minestom.server.network.player.PlayerConnection
import java.util.UUID

/**
 * Allows one session per account: like vanilla, a new login closes the older session.
 *
 * Minestom only refuses a second login when it authenticates players itself, not behind a proxy or in
 * offline mode. It also saves a leaving player on the tick after the connection closes, so the new login
 * waits for that. Otherwise it would load the data from before the old session.
 */
internal object DuplicateLogin {
    private const val TIMEOUT_MILLIS = 5_000L
    private const val POLL_MILLIS = 10L
    private val REPLACED = Component.translatable("multiplayer.disconnect.duplicate_login")
    private val STILL_CLOSING = Component.text("Your previous session is still closing; please reconnect in a moment")

    fun install(eventNode: EventNode<Event>) {
        // Runs first: a closing session clears state that other login listeners store for the same account.
        val node: EventNode<Event> = EventNode.all("duplicate-login").setPriority(Int.MIN_VALUE)
        node.addListener(AsyncPlayerPreLoginEvent::class.java) { replaceOlder(it.playerUuid, it.connection) }
        // Two logins at the same time both pass the check above, before either has a player.
        node.addListener(AsyncPlayerConfigurationEvent::class.java) {
            if (it.isFirstConfig) replaceOlder(it.player.uuid, it.player.playerConnection)
        }
        eventNode.addChild(node)
    }

    // Both events run on the login's own virtual thread, so waiting here blocks nobody else.
    private fun replaceOlder(
        account: UUID,
        connection: PlayerConnection,
    ) {
        synchronized(this) {
            // Already replaced by a login that got here first.
            if (!connection.isOnline) return
            val players = MinecraftServer.getConnectionManager()
            (players.onlinePlayers + players.configPlayers)
                .filter { it.uuid == account && it.playerConnection !== connection }
                .forEach { it.kick(REPLACED) }
        }
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        // A player leaves its instance only after PlayerDisconnectEvent, which saves its data.
        while (MinecraftServer.getInstanceManager().instances.any { it.getPlayerByUuid(account) != null }) {
            if (System.currentTimeMillis() > deadline) {
                connection.kick(STILL_CLOSING)
                return
            }
            Thread.sleep(POLL_MILLIS)
        }
    }
}
