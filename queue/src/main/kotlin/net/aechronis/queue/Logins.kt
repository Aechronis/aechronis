package net.aechronis.queue

import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PreLoginEvent
import com.velocitypowered.api.event.player.PlayerChatEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

private val NAME = Regex("[A-Za-z0-9_]{1,16}")
private const val MIN_PASSWORD = 6
private const val LOGIN_SECONDS = 60L
private const val MAX_FAILURES = 5
private const val LOCKOUT_MILLIS = 300_000L

/**
 * Hybrid login: paid names are verified by Mojang as usual, every other name joins offline and must give a
 * password before leaving the waiting server. [enabled] off leaves the proxy's own online mode in charge.
 */
class Logins(
    private val plugin: Any,
    private val proxy: ProxyServer,
    private val enabled: Boolean,
    accountsFile: Path,
    private val onLogin: (Player) -> Unit,
) {
    private class Failures(
        val count: Int,
        val until: Long,
    )

    private val accounts = Accounts(accountsFile)
    private val paidNames = PaidNames()

    /** Connections, not ids: a second login under the same name must not inherit or end the first one's. */
    private val loggedIn: MutableSet<Player> = ConcurrentHashMap.newKeySet()

    /** Wrong passwords by address. */
    private val failures = ConcurrentHashMap<String, Failures>()

    fun register() {
        command("login", LoginCommand())
        command("register", RegisterCommand())
    }

    /** True while the player still owes a password. */
    fun isPending(player: Player): Boolean = enabled && !player.isOnlineMode && player !in loggedIn

    /** Tells a pending player what to type and drops them if they don't, so nobody can sit on a name. */
    fun prompt(player: Player) {
        val registered = accounts.registeredName(player.username) != null
        val usage = if (registered) "/login <password>" else "/register <password> <password>"
        say(player, "Type $usage", NamedTextColor.GOLD)
        proxy.scheduler
            .buildTask(plugin, Runnable { if (player.isActive && isPending(player)) kick(player, "You took too long to log in.") })
            .delay(Duration.ofSeconds(LOGIN_SECONDS))
            .schedule()
    }

    @Subscribe
    fun onPreLogin(event: PreLoginEvent): EventTask? {
        if (!enabled || !event.result.isAllowed) return null
        return EventTask.async { decide(event) }
    }

    private fun decide(event: PreLoginEvent) {
        val name = event.username
        if (!NAME.matches(name)) return deny(event, "That username is not allowed.")
        when (paidNames.isPaid(name, System.currentTimeMillis())) {
            true -> {
                event.result = PreLoginEvent.PreLoginComponentResult.forceOnlineMode()
            }
            false -> {
                // Only here, so one player's wrong passwords never keep out paid players on the same address.
                if (isLockedOut(event.connection.remoteAddress)) {
                    return deny(event, "Too many wrong passwords. Try again in a few minutes.")
                }
                // Offline ids depend on the capitals, so another spelling would be another player.
                val registered = accounts.registeredName(name)
                if (registered != null && registered != name) return deny(event, "Join as $registered, with the same capitals.")
                event.result = PreLoginEvent.PreLoginComponentResult.forceOfflineMode()
            }
            null -> deny(event, "Could not check your name with Mojang. Try again shortly.")
        }
    }

    @Subscribe
    fun onChat(event: PlayerChatEvent) {
        // Mostly catches a password typed without the slash. Offline players' chat is unsigned, so denying is safe.
        if (!isPending(event.player)) return
        event.result = PlayerChatEvent.ChatResult.denied()
        say(event.player, "Log in first.", NamedTextColor.RED)
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        loggedIn.remove(event.player)
    }

    private fun isLockedOut(address: InetSocketAddress): Boolean {
        val failed = failures[address.address.hostAddress] ?: return false
        return failed.count >= MAX_FAILURES && failed.until > System.currentTimeMillis()
    }

    private fun succeed(player: Player) {
        failures.remove(player.remoteAddress.address.hostAddress)
        loggedIn.add(player)
        say(player, "Logged in.", NamedTextColor.GREEN)
        onLogin(player)
    }

    private fun fail(player: Player) {
        val now = System.currentTimeMillis()
        failures.values.removeIf { it.until <= now }
        val count =
            failures
                .compute(player.remoteAddress.address.hostAddress) { _, old ->
                    Failures((old?.count ?: 0) + 1, now + LOCKOUT_MILLIS)
                }!!
                .count
        if (count >= MAX_FAILURES) kick(player, "Too many wrong passwords.") else say(player, "Wrong password.", NamedTextColor.RED)
    }

    private inner class LoginCommand : SimpleCommand {
        override fun execute(invocation: SimpleCommand.Invocation) {
            val player = invocation.source() as? Player ?: return
            if (!isPending(player)) return say(player, "You are already logged in.", NamedTextColor.RED)
            val password = invocation.arguments().singleOrNull()
            if (password == null) return say(player, "Type /login <password>", NamedTextColor.RED)
            if (accounts.registeredName(player.username) == null) {
                return say(player, "Type /register <password> <password>", NamedTextColor.RED)
            }
            // Also refuses guesses already queued behind the one that got this address locked out.
            if (isLockedOut(player.remoteAddress)) return kick(player, "Too many wrong passwords.")
            if (accounts.check(player.username, password)) succeed(player) else fail(player)
        }
    }

    private inner class RegisterCommand : SimpleCommand {
        override fun execute(invocation: SimpleCommand.Invocation) {
            val player = invocation.source() as? Player ?: return
            if (!isPending(player)) return say(player, "You are already logged in.", NamedTextColor.RED)
            val (password, repeated) =
                invocation.arguments().takeIf { it.size == 2 }
                    ?: return say(player, "Type /register <password> <password>", NamedTextColor.RED)
            if (password != repeated) return say(player, "The passwords do not match.", NamedTextColor.RED)
            if (password.length < MIN_PASSWORD) return say(player, "Use at least $MIN_PASSWORD characters.", NamedTextColor.RED)
            if (!accounts.register(player.username, password)) return say(player, "Type /login <password>", NamedTextColor.RED)
            succeed(player)
        }
    }

    private fun command(
        name: String,
        command: SimpleCommand,
    ) {
        proxy.commandManager.register(
            proxy.commandManager
                .metaBuilder(name)
                .plugin(plugin)
                .build(),
            command,
        )
    }

    private fun deny(
        event: PreLoginEvent,
        reason: String,
    ) {
        event.result = PreLoginEvent.PreLoginComponentResult.denied(Component.text(reason, NamedTextColor.RED))
    }

    private fun say(
        player: Player,
        text: String,
        color: NamedTextColor,
    ) {
        player.sendMessage(Component.text(text, color))
    }

    private fun kick(
        player: Player,
        reason: String,
    ) {
        player.disconnect(Component.text(reason, NamedTextColor.RED))
    }
}
