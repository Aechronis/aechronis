package net.aechronis.server

import ac.grim.grimac.minestom.MinestomSupport
import net.aechronis.server.commands.FluidsCommand
import net.aechronis.server.commands.SetSpawnCommand
import net.aechronis.server.dev.DevModuleWatcher
import net.aechronis.server.events.SpawnPointChangedEvent
import net.aechronis.server.io.TempFiles
import net.aechronis.server.listeners.DuplicateLogin
import net.aechronis.server.listeners.ResourcePackListener
import net.aechronis.server.modules.ModuleCommand
import net.aechronis.server.modules.ModuleContext
import net.aechronis.server.modules.ModuleLeakGuards
import net.aechronis.server.modules.ModuleManager
import net.aechronis.server.modules.PlayerAdmissionGate
import net.aechronis.server.network.ServerNetwork
import net.aechronis.server.resourcepack.EmbeddedResourcePack
import net.aechronis.server.resourcepack.ResourcePackServer
import net.aechronis.server.tasks.ChunkUnloader
import net.aechronis.server.tasks.TickWatchdog
import net.aechronis.server.tasks.WorldSaver
import net.aechronis.server.world.PlacementRuleFixes
import net.aechronis.server.world.ThrottledFluids
import net.aechronis.server.world.TrackedChunk
import net.aechronis.server.world.TrackedChunkLoader
import net.minestom.server.Auth
import net.minestom.server.MinecraftServer
import net.minestom.server.color.Color
import net.minestom.server.coordinate.Pos
import net.minestom.server.event.EventNode
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent
import net.minestom.server.event.player.PlayerPacketEvent
import net.minestom.server.event.server.ServerListPingEvent
import net.minestom.server.instance.InstanceContainer
import net.minestom.server.instance.anvil.AnvilLoader
import net.minestom.server.instance.block.Block
import net.minestom.server.network.packet.client.play.ClientVehicleMovePacket
import net.minestom.server.network.packet.server.play.VehicleMovePacket
import net.minestom.server.ping.Status
import net.minestom.server.registry.RegistryKey
import net.minestom.server.tag.Tag
import net.minestom.server.world.DimensionType
import net.minestom.server.world.attribute.EnvironmentAttribute
import org.everbuild.blocksandstuff.blocks.BlockBehaviorRuleRegistrations
import org.everbuild.blocksandstuff.blocks.BlockPickup
import org.everbuild.blocksandstuff.blocks.BlockPlacementRuleRegistrations
import org.everbuild.blocksandstuff.blocks.PlacedHandlerRegistration
import org.everbuild.blocksandstuff.blocks.group.VanillaBlockBehaviour
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

object Server {
    // This ID scopes persisted data such as Guard zones to the durable world/ instance.
    val primaryWorldInstanceId: UUID = UUID.fromString("d5ae5978-ac5d-395a-9872-e2ba4ae1b7c3")

    private val spawnXTag = Tag.Double("aechronis:spawn_x")
    private val spawnYTag = Tag.Double("aechronis:spawn_y")
    private val spawnZTag = Tag.Double("aechronis:spawn_z")
    private val spawnYawTag = Tag.Float("aechronis:spawn_yaw")
    private val spawnPitchTag = Tag.Float("aechronis:spawn_pitch")

    lateinit var fullbrightKey: RegistryKey<DimensionType>
    lateinit var instance: InstanceContainer
    var spawnPoint: Pos = Pos(0.0, 64.0, 0.0)
        private set
    val eventNode = EventNode.all("aechronis")

    fun loadSpawnPoint() {
        val tags = instance.tagHandler()
        val x = tags.getTag(spawnXTag) ?: return
        val y = tags.getTag(spawnYTag) ?: return
        val z = tags.getTag(spawnZTag) ?: return
        spawnPoint =
            Pos(
                x,
                y,
                z,
                tags.getTag(spawnYawTag) ?: 0.0f,
                tags.getTag(spawnPitchTag) ?: 0.0f,
            )
    }

    fun setSpawnPoint(position: Pos) {
        spawnPoint = position
        val tags = instance.tagHandler()
        tags.setTag(spawnXTag, position.x)
        tags.setTag(spawnYTag, position.y)
        tags.setTag(spawnZTag, position.z)
        tags.setTag(spawnYawTag, position.yaw)
        tags.setTag(spawnPitchTag, position.pitch)
        instance.saveInstance()
        eventNode.call(SpawnPointChangedEvent(position))
    }
}

fun main(args: Array<String>) {
    ModuleLeakGuards.install()
    MinestomSupport.prepare()
    System.setProperty("minestom.shutdown-on-signal", "false")
    TempFiles.reset(Path.of("aechronis-temp"))

    val port = args.getOrNull(0)?.toInt() ?: 25565
    val velocitySecret = args.getOrNull(1)
    val resourcePackDirectory =
        System.getProperty("aechronis.resourcePack.directory")?.let(Path::of)
            ?: EmbeddedResourcePack.defaultDirectory()

    val resourcePackPort = System.getProperty("aechronis.resourcePack.port")?.toInt() ?: port + 1
    val resourcePackServer =
        ResourcePackServer.start(
            address =
                InetSocketAddress(
                    System.getProperty("aechronis.resourcePack.bindAddress", "0.0.0.0"),
                    resourcePackPort,
                ),
            publicBaseUri = System.getProperty("aechronis.resourcePack.publicBaseUrl")?.let(::URI),
        )
    ServerShutdown.install(resourcePackServer)

    try {
        startMinecraftServer(port, velocitySecret, resourcePackDirectory, resourcePackServer)
    } catch (exception: Throwable) {
        ServerShutdown.shutdown()
        throw exception
    }
}

private fun startMinecraftServer(
    port: Int,
    velocitySecret: String?,
    resourcePackDirectory: Path,
    resourcePackServer: ResourcePackServer,
) {
    val server =
        when {
            System.getProperty("aechronis.dev.offlineAuth") == "true" -> MinecraftServer.init(Auth.Offline())
            velocitySecret == null -> MinecraftServer.init(Auth.Online())
            else -> MinecraftServer.init(Auth.Velocity(velocitySecret))
        }

    // Discovery and core registration happen after Minestom initialization. Install a minimal
    // cleanup plan immediately so failures in either phase cannot leave Minestom or the already
    // bound resource-pack server running.
    ServerShutdown.configure(
        beginShutdown = {},
        stopWorldSaver = {},
        persistModules = {},
        stopServer = MinecraftServer::stopCleanly,
        saveCoreWorld = {},
        closeModules = {},
    )

    val network = ServerNetwork(InetSocketAddress("0.0.0.0", port))
    ServerShutdown.registerNetwork(network)

    MinestomSupport.install(::AechronisPlayer)

    // register fullbright dimension
    val fullbright =
        DimensionType
            .builder()
            .skylight(false)
            .ambientLight(1.0f)
            .modifyAttribute(
                EnvironmentAttribute.AMBIENT_LIGHT_COLOR,
                EnvironmentAttribute.Modifier.Override(Color.CODEC),
                Color.WHITE,
            ).build()

    Server.fullbrightKey = MinecraftServer.getDimensionTypeRegistry().register("aechronis:fullbright", fullbright)

    MinecraftServer.getGlobalEventHandler().addChild(Server.eventNode)
    // Minestom checks this for players on foot only. A vehicle entering an unloaded chunk leaves its rider half
    // moved: outside any chunk, and with no new chunks sent to them.
    Server.eventNode.addListener(PlayerPacketEvent::class.java) { event ->
        val target = (event.packet as? ClientVehicleMovePacket)?.position() ?: return@addListener
        val vehicle = event.player.vehicle ?: return@addListener
        if (vehicle.position.sameChunk(target) || vehicle.instance?.isChunkLoaded(target) != false) return@addListener
        event.isCancelled = true
        event.player.sendPacket(VehicleMovePacket(vehicle.position))
    }

    Server.eventNode.addListener(ServerListPingEvent::class.java) { event ->
        // Minestom defaults to online + 1, so ajQueue's transfer reservation makes it appear full.
        // Advertise the same fixed capacity as the proxy while keeping the actual online count.
        event.status =
            Status
                .builder(event.status)
                .playerInfo(MinecraftServer.getConnectionManager().onlinePlayerCount, 9999)
                .build()
    }
    Server.eventNode.addListener(AsyncPlayerConfigurationEvent::class.java) { event ->
        // keep the server joinable when an iteration is intentionally disabled
        event.spawningInstance = Server.instance
    }
    PositionSync.install(Server.eventNode)

    // create instance
    val worldPath = Path.of("world")
    Files.createDirectories(worldPath)
    val worldDimension = DimensionType.OVERWORLD.key()
    Server.instance =
        InstanceContainer(
            Server.primaryWorldInstanceId,
            Server.fullbrightKey,
            TrackedChunkLoader(
                AnvilLoader(worldPath, worldDimension),
                // The Anvil loader's region directory for this dimension.
                worldPath.resolve("dimensions/${worldDimension.namespace()}/${worldDimension.value()}/region"),
            ),
        )
    Server.instance.setChunkSupplier(::TrackedChunk)
    // dev only: fill chunks missing from the world files with a stone superflat (y 0..63); devRun sets the flag
    if (System.getProperty("aechronis.dev.superflat") == "true") {
        Server.instance.setGenerator { unit -> unit.modifier().fillHeight(0, 64, Block.STONE) }
    }
    MinecraftServer.getInstanceManager().registerInstance(Server.instance)
    Server.loadSpawnPoint()

    val moduleDirectory = Path.of(System.getProperty("aechronis.modules.directory", "modules"))
    val moduleManager = ModuleManager.discover(moduleDirectory)
    val devWatcher = DevModuleWatcher.fromSystemProperties(moduleDirectory, moduleManager::reloadWithInstall)
    val moduleContext =
        ModuleContext(
            saveCoreWorld = WorldSaver::saveWorldAndWait,
            resourcePackDirectory = resourcePackDirectory,
            resourcePackServer = resourcePackServer,
            liveExecutor = { MinecraftServer.getSchedulerManager().scheduleNextTick(it) },
            liveExecutionAvailable = { MinecraftServer.process().isAlive },
            network = network,
        )

    ServerShutdown.configure(
        beginShutdown = {
            TickWatchdog.shutdown()
            devWatcher?.close()
            moduleManager.beginShutdown()
        },
        stopWorldSaver = {
            ChunkUnloader.shutdown()
            WorldSaver.shutdown()
        },
        persistModules = { moduleManager.persistForShutdown(moduleContext) },
        stopServer = MinecraftServer::stopCleanly,
        saveCoreWorld = WorldSaver::saveWorldAndWait,
        closeModules = moduleManager::close,
    )

    DuplicateLogin.install(MinecraftServer.getGlobalEventHandler())

    // This core-owned gate spans the gaps where one complete module generation is being replaced
    // by another. It must be installed before the module baseline is captured during initialize.
    PlayerAdmissionGate(moduleManager::isAcceptingPlayers).install(Server.eventNode)

    // Core registrations must exist before the module manager captures its baseline.
    MinecraftServer.getCommandManager().register(ModuleCommand(moduleManager))
    MinecraftServer.getCommandManager().register(SetSpawnCommand())
    MinecraftServer.getCommandManager().register(FluidsCommand())
    ResourcePackListener.initialize(resourcePackServer)

    BlockPlacementRuleRegistrations.registerDefault()
    PlacementRuleFixes.register()
    // Concrete powder's water check reads neighbouring blocks during chunk loads, where its own chunk
    // is not registered yet; the exception aborted the load and the chunk went missing.
    BlockBehaviorRuleRegistrations.register(
        *VanillaBlockBehaviour.ALL.filter { it !== VanillaBlockBehaviour.CONCRETE_POWDER }.toTypedArray(),
    )
    PlacedHandlerRegistration.registerDefault()
    BlockPickup.enable()
    ThrottledFluids.enable()

    moduleManager.initialize(moduleContext)
    WorldSaver.start { moduleManager.saveCheckpoint(moduleContext) }
    ChunkUnloader.start()

    network.start(server)
    TickWatchdog.start()
    devWatcher?.start()
    ConsoleCommandReader.start()
}
