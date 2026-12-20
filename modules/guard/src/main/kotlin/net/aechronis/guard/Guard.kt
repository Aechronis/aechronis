package net.aechronis.guard

import net.aechronis.combat.events.ExplosionBlockDamageEvent
import net.aechronis.combat.events.VehicleSpawnEvent
import net.aechronis.guard.commands.GuardCommand
import net.aechronis.guard.flags.BooleanFlagValue
import net.aechronis.guard.flags.FlagName
import net.aechronis.guard.listeners.BlockBreakListener
import net.aechronis.guard.listeners.BlockInteractListener
import net.aechronis.guard.listeners.BlockPlaceListener
import net.aechronis.guard.listeners.DamageListener
import net.aechronis.guard.listeners.MoveListener
import net.aechronis.guard.listeners.TeleportListener
import net.aechronis.guard.objects.ZonePolicy
import net.aechronis.guard.storage.ZoneRegistry
import net.aechronis.guard.storage.ZoneStorage
import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModuleCommands
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.modules.ModulePermissions
import net.aechronis.server.modules.ModuleStartupTimings.measure
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.entity.EntityTeleportEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.event.player.PlayerMoveEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object Guard {
    lateinit var eventNode: EventNode<Event>
        private set

    private val initialized = AtomicBoolean()
    private val storage = ZoneStorage()
    private lateinit var config: GuardConfig
    private lateinit var policy: ZonePolicy
    private lateinit var registry: ZoneRegistry
    private val bypassOverrides = ConcurrentHashMap<UUID, Boolean>()
    private val saveLock = Any()
    private var command: GuardCommand? = null

    @Synchronized
    fun init(config: GuardConfig = GuardConfig()) {
        check(!initialized.get()) { "Guard is already initialized" }
        // Validate the complete registry before publishing any state. Failed initialization may
        // still be followed by saveState/shutdown, which must not overwrite the rejected file.
        val loadedRegistry =
            measure("Zone data") {
                ZoneRegistry().apply { replaceAll(storage.load(config.dataPath)) }
            }
        this.config = config
        registry = loadedRegistry
        initialized.set(true)
        try {
            measure("Protection policy") {
                ModulePermissions.register(config.bypassPermission)
                eventNode = EventNode.all("guard").setPriority(-1000)
                policy =
                    ZonePolicy(
                        config.defaultFlags
                            .mapNotNull { (name, value) ->
                                (value as? BooleanFlagValue)?.let { name to it }
                            }.toMap(),
                    )
            }

            measure("Protection listeners") {
                eventNode.addListener(PlayerBlockPlaceEvent::class.java, BlockPlaceListener::handle)
                eventNode.addListener(PlayerBlockBreakEvent::class.java, BlockBreakListener::handle)
                eventNode.addListener(PlayerBlockInteractEvent::class.java, BlockInteractListener::handle)
                eventNode.addListener(PlayerMoveEvent::class.java, MoveListener::handle)
                eventNode.addListener(EntityTeleportEvent::class.java, TeleportListener::handle)
                eventNode.addListener(EntityDamageEvent::class.java, DamageListener::handle)
                eventNode.addListener(ExplosionBlockDamageEvent::class.java, ::handleExplosion)
                eventNode.addListener(VehicleSpawnEvent::class.java, ::handleVehicleSpawn)
                ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), eventNode)
            }
            measure("Commands") {
                command = GuardCommand(config.adminPermission, config.bypassPermission)
                ModuleCommands
                    .register(command!!)
            }
        } catch (error: Throwable) {
            runCatching(::shutdown).onFailure(error::addSuppressed)
            throw error
        }
    }

    fun zones(): ZoneRegistry {
        check(initialized.get()) { "Guard is not initialized" }
        return registry
    }

    fun check(
        player: Player,
        x: Int,
        y: Int,
        z: Int,
        flag: FlagName,
        deny: () -> Unit,
    ) {
        check(x, y, z, flag, player, deny)
    }

    fun check(
        x: Int,
        y: Int,
        z: Int,
        flag: FlagName,
        actor: Player? = null,
        deny: () -> Unit,
    ) {
        if (policy.allows(registry.find(x, y, z), flag)) return
        // Bypass needs a permission lookup, so only pay for it when the action would be denied.
        if (actor?.let(::isBypassing) == true) return
        deny()
        actor?.let { config.onDenied(it, flag) }
    }

    private fun handleExplosion(event: ExplosionBlockDamageEvent) {
        if (event.isCancelled) return

        val positions =
            buildSet {
                add(Triple(event.position.blockX(), event.position.blockY(), event.position.blockZ()))
                event.changes.forEach { change ->
                    add(Triple(change.position.blockX(), change.position.blockY(), change.position.blockZ()))
                }
            }
        for ((x, y, z) in positions) {
            var denied = false
            check(x, y, z, FlagName.EXPLOSION, event.sourcePlayer) { denied = true }
            if (denied) {
                event.isCancelled = true
                return
            }
        }
    }

    private fun handleVehicleSpawn(event: VehicleSpawnEvent) {
        if (event.isCancelled) return
        check(
            event.position.blockX(),
            event.position.blockY(),
            event.position.blockZ(),
            FlagName.VEHICLE_SPAWN,
            event.player,
        ) {
            event.isCancelled = true
        }
    }

    fun isBypassing(player: Player): Boolean =
        config.bypass(player) ||
            (player.hasPermission(config.bypassPermission) && bypassOverrides[player.uuid] != false)

    fun toggleBypass(player: Player): Boolean {
        val enabled = !isBypassing(player)
        bypassOverrides[player.uuid] = enabled
        return enabled
    }

    fun save() {
        if (!initialized.get()) return
        synchronized(saveLock) {
            storage.save(config.dataPath, registry.all())
        }
    }

    @Synchronized
    fun shutdown() {
        if (!initialized.get()) return

        if (this::eventNode.isInitialized) {
            MinecraftServer.getGlobalEventHandler().removeChild(eventNode)
        }
        command?.let { registered ->
            ModuleCommands
                .unregister(registered)
            command = null
        }
        save()
        bypassOverrides.clear()
        TeleportListener.reset()
        if (this::registry.isInitialized) registry.replaceAll(emptyList())
        initialized.set(false)
    }
}
