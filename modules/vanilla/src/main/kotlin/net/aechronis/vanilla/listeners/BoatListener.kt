package net.aechronis.vanilla.listeners

import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.Vanilla
import net.aechronis.vanilla.managers.Items
import net.minestom.server.MinecraftServer
import net.minestom.server.collision.BoundingBox
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.event.entity.EntityAttackEvent
import net.minestom.server.event.entity.EntityTeleportEvent
import net.minestom.server.event.instance.RemoveEntityFromInstanceEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerEntityInteractEvent
import net.minestom.server.event.player.PlayerInputEvent
import net.minestom.server.event.player.PlayerUseItemEvent
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.timer.TaskSchedule
import kotlin.math.floor

object BoatListener {
    private const val PLACEMENT_RANGE = 5.0
    private const val RAY_STEP = 0.05

    private val boatTypes =
        mapOf(
            Material.OAK_BOAT to EntityType.OAK_BOAT,
            Material.OAK_CHEST_BOAT to EntityType.OAK_CHEST_BOAT,
            Material.SPRUCE_BOAT to EntityType.SPRUCE_BOAT,
            Material.SPRUCE_CHEST_BOAT to EntityType.SPRUCE_CHEST_BOAT,
            Material.BIRCH_BOAT to EntityType.BIRCH_BOAT,
            Material.BIRCH_CHEST_BOAT to EntityType.BIRCH_CHEST_BOAT,
            Material.JUNGLE_BOAT to EntityType.JUNGLE_BOAT,
            Material.JUNGLE_CHEST_BOAT to EntityType.JUNGLE_CHEST_BOAT,
            Material.ACACIA_BOAT to EntityType.ACACIA_BOAT,
            Material.ACACIA_CHEST_BOAT to EntityType.ACACIA_CHEST_BOAT,
            Material.CHERRY_BOAT to EntityType.CHERRY_BOAT,
            Material.CHERRY_CHEST_BOAT to EntityType.CHERRY_CHEST_BOAT,
            Material.DARK_OAK_BOAT to EntityType.DARK_OAK_BOAT,
            Material.DARK_OAK_CHEST_BOAT to EntityType.DARK_OAK_CHEST_BOAT,
            Material.PALE_OAK_BOAT to EntityType.PALE_OAK_BOAT,
            Material.PALE_OAK_CHEST_BOAT to EntityType.PALE_OAK_CHEST_BOAT,
            Material.MANGROVE_BOAT to EntityType.MANGROVE_BOAT,
            Material.MANGROVE_CHEST_BOAT to EntityType.MANGROVE_CHEST_BOAT,
            Material.BAMBOO_RAFT to EntityType.BAMBOO_RAFT,
            Material.BAMBOO_CHEST_RAFT to EntityType.BAMBOO_CHEST_RAFT,
        )

    private val boatEntityTypes = boatTypes.values.toSet()
    private val boatItems = boatTypes.entries.associate { (material, entityType) -> entityType to material }

    private val chestBoatEntityTypes =
        setOf(
            EntityType.OAK_CHEST_BOAT,
            EntityType.SPRUCE_CHEST_BOAT,
            EntityType.BIRCH_CHEST_BOAT,
            EntityType.JUNGLE_CHEST_BOAT,
            EntityType.ACACIA_CHEST_BOAT,
            EntityType.CHERRY_CHEST_BOAT,
            EntityType.DARK_OAK_CHEST_BOAT,
            EntityType.PALE_OAK_CHEST_BOAT,
            EntityType.MANGROVE_CHEST_BOAT,
            EntityType.BAMBOO_CHEST_RAFT,
        )

    fun onUseItem(event: PlayerUseItemEvent) {
        if (event.isCancelled) return

        val player = event.player
        val held = player.getItemInHand(event.hand)
        val entityType = boatTypes[held.material()] ?: return
        if (player.gameMode == GameMode.SPECTATOR) return

        val eyePosition = player.position.add(0.0, player.eyeHeight, 0.0)
        val placementPosition =
            findWaterPlacementPosition(
                player.instance,
                eyePosition,
                eyePosition.direction(),
            ) ?: return

        val boat = Entity(entityType)
        // Not noGravity: the flag reaches the driver's client, whose boat then never falls and can fly. Zero server gravity instead.
        boat.aerodynamics = boat.aerodynamics.withGravity(0.0)
        // The driver's client simulates the boat; the periodic sync's zero velocity packet would
        // stop it dead every few seconds. The server never moves boats itself, so skip the sync.
        // Int.MAX_VALUE, not Long.MAX_VALUE: ticks + Long.MAX_VALUE overflows and syncs every tick.
        boat.synchronizationTicks = Int.MAX_VALUE.toLong()
        boat.synchronizeNextTick()
        if (!canPlaceAt(event.instance, placementPosition, boat.boundingBox)) return

        val spawn = boat.setInstance(event.instance, placementPosition)
        if (spawn == null) return

        event.isCancelled = true
        if (player.gameMode != GameMode.CREATIVE) {
            player.setItemInHand(event.hand, held.consume(1))
        }
    }

    fun onInteract(event: PlayerEntityInteractEvent) {
        val player = event.player
        val boat = event.target
        if (boat.entityType !in boatEntityTypes) return
        if (player.gameMode == GameMode.SPECTATOR || player.vehicle != null) return

        val capacity = if (boat.entityType in chestBoatEntityTypes) 1 else 2
        if (boat.passengers.size >= capacity) return

        boat.addPassenger(player)
    }

    fun onAttack(event: EntityAttackEvent) {
        val player = event.entity as? Player ?: return
        if (player.gameMode == GameMode.SPECTATOR) return

        val boat = event.target
        val material = boatItems[boat.entityType] ?: return
        val instance = boat.instance ?: return
        val position = boat.position

        boat.remove()
        if (player.gameMode != GameMode.CREATIVE) {
            Items.spawn(instance, position, ItemStack.of(material))
        }
    }

    fun onInput(event: PlayerInputEvent) {
        if (!event.hasPressedShiftKey()) return

        val player = event.player
        val boat = player.vehicle ?: return
        if (boat.entityType !in boatEntityTypes) return

        boat.removePassenger(player)
    }

    // Minestom leaves the dead seated. A seated client ignores the teleport that respawns it, and
    // Grim sends a player it still counts as seated back to the boat.
    fun onDeath(event: PlayerDeathEvent) = leave(event.player)

    // Likewise for teleports. Out of range the client drops the boat, and Minestom never shows a player the
    // vehicle they sit on, so the boat would stay invisible to them.
    fun onTeleport(event: EntityTeleportEvent) {
        (event.entity as? Player)?.let(::leave)
    }

    fun onLeaveInstance(event: RemoveEntityFromInstanceEvent) {
        (event.entity as? Player)?.let(::leave)
    }

    private fun leave(player: Player) {
        val boat = player.vehicle ?: return
        if (boat.entityType in boatEntityTypes) boat.removePassenger(player)
    }

    // Only a driver's client simulates a boat, so an empty one stays wherever its last driver left it.
    private fun settleEmptyBoats() {
        for (instance in MinecraftServer.getInstanceManager().instances) {
            for (boat in instance.entities) {
                if (boat.entityType in boatEntityTypes && boat.passengers.isEmpty()) settle(instance, boat)
            }
        }
    }

    private fun settle(
        instance: Instance,
        boat: Entity,
    ) {
        val position = boat.position
        val x = position.blockX()
        val z = position.blockZ()
        if (!instance.isChunkLoaded(x shr 4, z shr 4)) return
        var y = floor(position.y + Vec.EPSILON).toInt()
        if (instance.getBlock(x, y, z).compare(Block.WATER)) {
            // Submerged: float up to the surface.
            while (y < position.y + 64 && instance.getBlock(x, y, z).compare(Block.WATER)) y++
        } else {
            // Hanging over air: drop onto the water, or the ground if there is none.
            var steps = 0
            while (steps++ < 64 && instance.getBlock(x, y - 1, z).let { !it.solid() && !it.liquid() }) y--
        }
        if (y.toDouble() != position.y && kotlin.math.abs(y - position.y) > 0.01) boat.teleport(position.withY(y.toDouble()))
    }

    internal fun entityType(material: Material): EntityType? = boatTypes[material]

    internal fun findWaterPlacementPosition(
        instance: Instance?,
        eyePosition: Pos,
        direction: Vec,
    ): Pos? {
        if (instance == null || direction.isZero) return null

        var distance = 0.0
        while (distance <= PLACEMENT_RANGE) {
            val point = eyePosition.add(direction.mul(distance))
            val block = instance.getBlock(point)
            if (block.compare(Block.WATER)) {
                return Pos(point.x, point.blockY() + 1.0, point.z, eyePosition.yaw, 0f)
            }
            val collisionShape = block.registry()?.collisionShape()
            if (collisionShape != null && !collisionShape.relativeEnd().isZero) return null
            distance += RAY_STEP
        }
        return null
    }

    private fun canPlaceAt(
        instance: Instance,
        position: Pos,
        boundingBox: BoundingBox,
    ): Boolean {
        val minX = floor(position.x + boundingBox.minX()).toInt()
        val maxX = floor(position.x + boundingBox.maxX() - Vec.EPSILON).toInt()
        val minY = floor(position.y + boundingBox.minY()).toInt()
        val maxY = floor(position.y + boundingBox.maxY() - Vec.EPSILON).toInt()
        val minZ = floor(position.z + boundingBox.minZ()).toInt()
        val maxZ = floor(position.z + boundingBox.maxZ() - Vec.EPSILON).toInt()

        for (x in minX..maxX) {
            for (y in minY..maxY) {
                for (z in minZ..maxZ) {
                    val blockPosition = Vec(x.toDouble(), y.toDouble(), z.toDouble())
                    val shape = instance.getBlock(x, y, z).registry()?.collisionShape() ?: continue
                    if (shape.intersectBox(position.sub(blockPosition), boundingBox)) return false
                }
            }
        }

        return instance.getNearbyEntities(position, 3.0).none { entity ->
            entity.hasEntityCollision() &&
                entity.boundingBox.intersectBox(entity.position.sub(position), boundingBox)
        }
    }

    fun init() {
        Vanilla.eventNode.addListener(PlayerUseItemEvent::class.java, BoatListener::onUseItem)
        Vanilla.eventNode.addListener(PlayerEntityInteractEvent::class.java, BoatListener::onInteract)
        Vanilla.eventNode.addListener(EntityAttackEvent::class.java, BoatListener::onAttack)
        Vanilla.eventNode.addListener(PlayerInputEvent::class.java, BoatListener::onInput)
        Vanilla.eventNode.addListener(PlayerDeathEvent::class.java, BoatListener::onDeath)
        Vanilla.eventNode.addListener(EntityTeleportEvent::class.java, BoatListener::onTeleport)
        Vanilla.eventNode.addListener(RemoveEntityFromInstanceEvent::class.java, BoatListener::onLeaveInstance)
        ModuleScheduler
            .buildTask(::settleEmptyBoats)
            .repeat(TaskSchedule.tick(10))
            .schedule()
    }
}
