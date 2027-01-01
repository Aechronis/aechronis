package net.aechronis.queue

import com.google.inject.Inject
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.KickedFromServerEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.ConnectionRequestBuilder
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import net.kyori.adventure.resource.ResourcePackInfo
import net.kyori.adventure.resource.ResourcePackRequest
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.slf4j.Logger
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Properties
import java.util.UUID

private val DEFAULTS =
    """
    # Players let into the main server per second.
    rate=2
    # Players who may be joining at once, so one slow resource pack load does not hold up the rest.
    max-connecting=10
    # Server names from velocity.toml.
    waiting-server=limbo
    main-server=main
    # Written by the game server.
    tier-file=../main/queue-tiers.txt
    # A refusal containing one of these removes the player from the queue instead of retrying.
    refusals=banned,blacklisted,rally cap,home was captured,not whitelisted,resource pack,Invalid Version
    # Offered on the waiting server. Keep equal to the main server's pack so it is downloaded once. Blank for none.
    resource-pack=https://cdn.modrinth.com/data/hJAzl1Bs/versions/lk2oxwrP/Excalibur_V26.3_01.zip
    resource-pack-sha1=97348d602be6def05fdfa9eee339ac64be5badd6
    # true lets players without a paid account join with a password. Paid names are still verified by Mojang.
    cracked-players=false
    """.trimIndent() + "\n"

private const val KEEP_PLACE_MILLIS = 120_000L
private const val RETRY_MILLIS = 5_000L

class QueuePlugin
    @Inject
    constructor(
        private val proxy: ProxyServer,
        private val logger: Logger,
        @DataDirectory private val directory: Path,
    ) {
        private val lock = Any()
        private val config = Properties()
        private lateinit var tiers: Tiers
        private lateinit var queue: Queue
        private lateinit var logins: Logins

        private val connecting = HashSet<UUID>()
        private var maxConnecting = 0

        /** Lost their waiting server, so Velocity may move them straight on rather than disconnect them. */
        private val stranded = HashSet<UUID>()
        private var resourcePack: ResourcePackInfo? = null

        @Volatile
        private var mainUp = false

        @Subscribe
        fun onInitialize(event: ProxyInitializeEvent) {
            val file = directory.resolve("queue.properties")
            if (!Files.exists(file)) {
                Files.createDirectories(directory)
                Files.writeString(file, DEFAULTS)
            }
            config.load(DEFAULTS.reader())
            Files.newBufferedReader(file).use(config::load)
            tiers = Tiers(Path.of(config.getProperty("tier-file")))
            queue = Queue(KEEP_PLACE_MILLIS, tiers::of)

            resourcePack =
                config.getProperty("resource-pack").takeIf { it.isNotBlank() }?.let {
                    ResourcePackInfo
                        .resourcePackInfo()
                        .uri(URI(it))
                        .hash(config.getProperty("resource-pack-sha1"))
                        .build()
                }
            proxy.commandManager.register(
                proxy.commandManager
                    .metaBuilder("join")
                    .plugin(this)
                    .build(),
                JoinCommand(),
            )

            logins =
                Logins(this, proxy, config.getProperty("cracked-players").toBoolean(), directory.resolve("accounts.properties"), ::welcome)
            logins.register()
            proxy.eventManager.register(this, logins)

            maxConnecting = config.getProperty("max-connecting").toInt()
            require(maxConnecting > 0) { "max-connecting must be above 0" }
            val rate = config.getProperty("rate").toDouble()
            require(rate > 0 && rate <= 1000) { "rate must be above 0 and at most 1000" }
            repeat(Duration.ofMillis((1000 / rate).toLong())) { admitNext() }
            repeat(Duration.ofSeconds(1)) { refresh() }
        }

        /** The queue is the only way from the waiting server to the main one, or `/server` would skip it. */
        @Subscribe
        fun onPreConnect(event: ServerPreConnectEvent) {
            val player = event.player
            // Without a password nobody gets past the waiting server, not even when it goes down.
            if (logins.isPending(player)) {
                // Denied, not redirected: with the waiting server down a redirect and Velocity's fallback would loop.
                if (event.originalServer.serverInfo.name != config.getProperty("waiting-server")) {
                    event.result = ServerPreConnectEvent.ServerResult.denied()
                }
                return
            }
            val target =
                event.result.server
                    .orElse(null)
                    ?.serverInfo
                    ?.name
            if (target != config.getProperty("main-server") || !isWaiting(player)) return
            synchronized(lock) { if (player.uniqueId in connecting || player.uniqueId in stranded) return }
            event.result = ServerPreConnectEvent.ServerResult.denied()
            player.sendMessage(Component.text("Type /join to get to the main server.", NamedTextColor.RED))
        }

        @Subscribe
        fun onKicked(event: KickedFromServerEvent) {
            if (event.server.serverInfo.name != config.getProperty("waiting-server")) return
            synchronized(lock) { stranded.add(event.player.uniqueId) }
        }

        /** Nobody is queued on arrival: players look around the waiting server until they ask to join. */
        @Subscribe
        fun onServerConnected(event: ServerPostConnectEvent) {
            val player = event.player
            synchronized(lock) { stranded.remove(player.uniqueId) }
            if (isWaiting(player)) {
                offerResourcePack(player)
                if (logins.isPending(player)) logins.prompt(player) else welcome(player)
            } else {
                synchronized(lock) { queue.remove(player.uniqueId) }
            }
        }

        @Subscribe
        fun onDisconnect(event: DisconnectEvent) {
            // A second login refused as a duplicate says nothing about the session that is still online.
            if (event.loginStatus == DisconnectEvent.LoginStatus.CONFLICTING_LOGIN) return
            synchronized(lock) {
                queue.leave(event.player.uniqueId, System.currentTimeMillis())
                stranded.remove(event.player.uniqueId)
            }
        }

        private fun welcome(player: Player) {
            player.sendMessage(
                Component
                    .text("Look around, then ", NamedTextColor.GOLD)
                    .append(
                        Component
                            .text("[Join server]", NamedTextColor.GREEN, TextDecoration.BOLD)
                            .clickEvent(ClickEvent.runCommand("/join")),
                    ).append(Component.text(" or type /join.", NamedTextColor.GOLD)),
            )
        }

        private fun offerResourcePack(player: Player) {
            val pack = resourcePack ?: return
            if (player.appliedResourcePacks.any { it.id == pack.id() }) return
            player.sendResourcePacks(ResourcePackRequest.resourcePackRequest().packs(pack).build())
        }

        private inner class JoinCommand : SimpleCommand {
            override fun execute(invocation: SimpleCommand.Invocation) {
                val player = invocation.source() as? Player ?: return
                if (!isWaiting(player)) {
                    player.sendMessage(Component.text("You can only queue from the waiting server.", NamedTextColor.RED))
                    return
                }
                if (logins.isPending(player)) {
                    player.sendMessage(Component.text("Log in first.", NamedTextColor.RED))
                    return
                }
                synchronized(lock) { queue.join(player.uniqueId, System.currentTimeMillis()) }
                player.sendMessage(Component.text("You are in the queue.", NamedTextColor.GREEN))
            }
        }

        private fun isWaiting(player: Player): Boolean =
            player.currentServer
                .map { it.serverInfo.name == config.getProperty("waiting-server") }
                .orElse(false)

        private fun admitNext() {
            if (!mainUp) return
            val main = server("main-server") ?: return
            val player =
                synchronized(lock) {
                    if (connecting.size >= maxConnecting) return
                    val next = queue.next(System.currentTimeMillis(), connecting) ?: return
                    val online = proxy.getPlayer(next).orElse(null)
                    // Gone without a disconnect event: left at the head, they would stall everyone behind.
                    if (online == null) queue.leave(next, System.currentTimeMillis()) else connecting.add(next)
                    online
                } ?: return
            player.createConnectionRequest(main).connect().whenComplete { result, error ->
                synchronized(lock) {
                    connecting.remove(player.uniqueId)
                    if (error != null || !result.isSuccessful) handleFailure(player, result)
                }
            }
        }

        private fun handleFailure(
            player: Player,
            result: ConnectionRequestBuilder.Result?,
        ) {
            val reason = result?.reasonComponent?.orElse(null)
            if (reason != null && isRefusal(reason)) {
                queue.remove(player.uniqueId)
                player.sendMessage(reason)
            } else {
                queue.delay(player.uniqueId, System.currentTimeMillis() + RETRY_MILLIS)
            }
        }

        private fun isRefusal(reason: Component): Boolean {
            val text = PlainTextComponentSerializer.plainText().serialize(reason)
            return config.getProperty("refusals").split(',').any { it.isNotBlank() && text.contains(it.trim(), ignoreCase = true) }
        }

        /** Once a second: see whether the main server answers, pick up new tiers, and show everyone their place. */
        private fun refresh() {
            val main = server("main-server") ?: return
            main.ping().whenComplete { _, error -> mainUp = error == null }
            val order =
                synchronized(lock) {
                    runCatching { tiers.reload() }.onFailure { logger.warn("Could not read queue tiers", it) }
                    queue.order(System.currentTimeMillis())
                }
            val waiting = server("waiting-server") ?: return
            val positions = order.withIndex().associate { (index, id) -> id to index }
            waiting.playersConnected.forEach { player ->
                val index = positions[player.uniqueId]
                val text =
                    when {
                        logins.isPending(player) -> "Log in to play"
                        index == null -> "Type /join to play"
                        mainUp -> "Queue position ${index + 1} of ${order.size}"
                        else -> "Server is restarting. You are in the queue."
                    }
                player.sendActionBar(Component.text(text, NamedTextColor.GOLD))
            }
        }

        private fun server(key: String): RegisteredServer? = proxy.getServer(config.getProperty(key)).orElse(null)

        private fun repeat(
            interval: Duration,
            task: () -> Unit,
        ) {
            proxy.scheduler
                .buildTask(this, Runnable { task() })
                .repeat(interval)
                .schedule()
        }
    }
