package net.aechronis.horses.managers

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.aechronis.horses.objects.HorseType
import net.aechronis.server.io.AtomicFiles
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.managers.Items
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.ServerFlag
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.EntityCreature
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.entity.metadata.animal.HorseMeta
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.inventory.AbstractInventory
import net.minestom.server.inventory.Inventory
import net.minestom.server.inventory.InventoryType
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.network.packet.server.play.ParticlePacket
import net.minestom.server.network.packet.server.play.SetPassengersPacket
import net.minestom.server.particle.Particle
import net.minestom.server.timer.Task
import net.minestom.server.timer.TaskSchedule
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * Tamed vanilla horses with vanilla breeding. Stat ranges are 20% above vanilla, so breeding
 * can reach 20% more health, speed and jump than any vanilla horse. Horses are saved to JSON
 * and, like other non-player entities, live only while their chunk is loaded.
 * Horses with a [HorseType] have its fixed stats instead and do not breed.
 */
object Horses {
    private const val MOUNT_COOLDOWN_MS = 3_000L
    private const val FORMAT_VERSION = 1
    private const val STAT_MULTIPLIER = 1.2
    private const val TICK_MS = 1_000L
    private const val LOVE_MS = 30_000L
    private const val BREED_COOLDOWN_MS = 5 * 60_000L
    private const val BREED_RANGE = 8.0
    private const val CROWD_RANGE = 16.0
    private const val CROWD_LIMIT = 12
    private const val GOLDEN_CARROT_HEAL = 4f
    private const val GOLDEN_APPLE_HEAL = 10f

    // Unridden horses are pushed apart from each other and from players walking into them.
    private const val HORSE_SPACING = 1.4
    private const val PLAYER_SPACING = 1.0
    private const val PUSH_STRENGTH = 8.0
    private const val MAX_PUSH_SPEED = 4.0

    // Small herds appear on grass some way off from players, and roam until someone saddles them.
    private const val WILD_SPAWN_CHANCE = 0.05
    private const val WILD_HERD_LIMIT = 4
    private const val WILD_CROWD_RANGE = 128.0
    private const val WILD_MIN_DISTANCE = 40.0
    private const val WILD_MAX_DISTANCE = 80.0
    private const val WILD_WANDER_CHANCE = 0.1
    private const val WILD_WANDER_RANGE = 8.0

    // Too low to notice, but not 0: jumping up a slope with 0, Grim takes the horse for grounded while the client does
    // not, and throws the rider off.
    private const val MIN_JUMP = 0.001

    // The pathfinder searches past its target and throws when it reads an unloaded chunk.
    private const val WILD_PATH_RANGE = 16.0
    private const val WILD_LOADED_CHUNKS = 2

    // Far enough for the fastest horse to stop, and for the client to get the chunk once it is loaded.
    private val LOADED_AHEAD = listOf(8.0, 16.0, 24.0)
    private val UNLOADED_AHEAD = AttributeModifier("horses:unloaded_ahead", -1.0, AttributeOperation.ADD_MULTIPLIED_TOTAL)

    // Minestom's default for horses, as in vanilla.
    private const val GRAVITY = 0.08

    // Ridden ground speed of a vanilla horse per point of its movement speed attribute.
    private const val BLOCKS_PER_SECOND_PER_SPEED = 42.16

    private val HEALTH_RANGE = 15.0 * STAT_MULTIPLIER..30.0 * STAT_MULTIPLIER
    private val SPEED_RANGE = 0.1125 * STAT_MULTIPLIER..0.3375 * STAT_MULTIPLIER
    private val JUMP_RANGE = 0.4 * STAT_MULTIPLIER..1.0 * STAT_MULTIPLIER

    @Serializable
    private data class SavedHorses(
        val version: Int,
        val horses: List<SavedHorse>,
    )

    @Serializable
    private data class SavedHorse(
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Float,
        val health: Float,
        val maxHealth: Double,
        val speed: Double,
        val jump: Double,
        val variant: String,
        val marking: String,
        val saddled: Boolean,
        val breedCooldownMs: Long,
        val type: String? = null,
    )

    private class HorseData(
        val type: HorseType? = null,
        val maxHealth: Double,
        val speed: Double,
        val jump: Double,
        val variant: HorseMeta.Variant,
        val marking: HorseMeta.Marking,
        var saddled: Boolean = false,
        var breedCooldownMs: Long = 0,
        var loveRemainingMs: Long = 0,
        var rider: Player? = null,
    ) {
        // Players who see both the horse and its rider, and were told that one sits on the other.
        var seatedFor: Set<Player> = emptySet()

        // Wild horses belong to nobody until saddled, so they come and go with their chunk.
        val isRoaming get() = type == HorseType.WILD && !saddled
    }

    private data class ChunkKey(
        val x: Int,
        val z: Int,
    )

    private val horses = ConcurrentHashMap<EntityCreature, HorseData>()

    // Horses whose chunk is unloaded; they respawn when it loads again.
    private val dormant = ConcurrentHashMap<ChunkKey, MutableList<SavedHorse>>()
    private val mountBlockedUntil = ConcurrentHashMap<UUID, Long>()
    private lateinit var file: Path
    private lateinit var world: Instance
    private var tickTask: Task? = null
    private var pushTask: Task? = null

    /** Whether wild horses appear on their own around players; off unless an iteration turns it on. */
    var spawnWildHorses = false

    /** Why a player may not ride, or null when they may. Also throws off riders it starts to refuse. */
    var rideRestriction: (Player) -> Component? = { null }

    fun init(
        path: Path,
        instance: Instance,
    ) {
        file = path
        world = instance
        load()
        tickTask =
            ModuleScheduler
                .buildTask { tick() }
                .delay(TaskSchedule.millis(TICK_MS))
                .repeat(TaskSchedule.millis(TICK_MS))
                .schedule()
        pushTask =
            ModuleScheduler
                .buildTask {
                    releaseLostRiders()
                    holdAtUnloadedChunks()
                    pushApart()
                    throwOffRestrictedRiders()
                    seatRiders()
                }.repeat(TaskSchedule.tick(1))
                .schedule()
    }

    fun isHorse(entity: Any?): Boolean = entity is EntityCreature && horses.containsKey(entity)

    // ================
    // SPAWNING
    // ================

    /** Spawns a fresh tamed adult with vanilla-distributed stats raised by 20%. */
    fun spawnFromEgg(
        instance: Instance,
        position: Pos,
    ) {
        val data =
            HorseData(
                maxHealth = (15.0 + Random.nextInt(8) + Random.nextInt(9)) * STAT_MULTIPLIER,
                speed = (0.45 + Random.nextDouble() * 0.3 + Random.nextDouble() * 0.3 + Random.nextDouble() * 0.3) * 0.25 * STAT_MULTIPLIER,
                jump = (0.4 + Random.nextDouble() * 0.2 + Random.nextDouble() * 0.2 + Random.nextDouble() * 0.2) * STAT_MULTIPLIER,
                variant = HorseMeta.Variant.entries.random(),
                marking = HorseMeta.Marking.entries.random(),
            )
        spawn(instance, position, data, data.maxHealth.toFloat())
    }

    /** Spawns a full-grown horse with the fixed stats of [type]. */
    fun spawnTyped(
        instance: Instance,
        position: Pos,
        type: HorseType,
    ) {
        spawn(instance, position, typedData(type, HorseMeta.Marking.entries.random()), type.maxHealth.toFloat())
    }

    private fun typedData(
        type: HorseType,
        marking: HorseMeta.Marking,
        saddled: Boolean = false,
    ) = HorseData(
        type = type,
        maxHealth = type.maxHealth,
        speed = type.blocksPerSecond / BLOCKS_PER_SECOND_PER_SPEED,
        jump = type.jump,
        variant = type.variant,
        marking = marking,
        saddled = saddled,
    )

    private fun spawn(
        instance: Instance,
        position: Pos,
        data: HorseData,
        health: Float,
    ): EntityCreature {
        val horse = EntityCreature(EntityType.HORSE)
        horse.getAttribute(Attribute.MAX_HEALTH).baseValue = data.maxHealth
        horse.getAttribute(Attribute.MOVEMENT_SPEED).baseValue = data.speed
        horse.getAttribute(Attribute.JUMP_STRENGTH).baseValue = data.jump.coerceAtLeast(MIN_JUMP)
        horse.health = health.coerceIn(1f, data.maxHealth.toFloat())
        horse.editEntityMeta(HorseMeta::class.java) { meta ->
            // Tamed horses can be steered by their rider once saddled.
            meta.isTamed = true
            meta.setVariantAndMarking(data.variant, data.marking)
        }
        if (data.saddled) horse.setEquipment(EquipmentSlot.SADDLE, ItemStack.of(Material.SADDLE))
        horses[horse] = data
        horse.setInstance(instance, position)
        return horse
    }

    // ================
    // INTERACTION
    // ================

    /** Returns true when [stack] was used on the horse and one should be consumed. */
    fun feed(
        horse: EntityCreature,
        stack: ItemStack,
    ): Boolean {
        val data = horses[horse] ?: return false
        val heal =
            when (stack.material()) {
                Material.GOLDEN_CARROT -> GOLDEN_CARROT_HEAL
                Material.GOLDEN_APPLE -> GOLDEN_APPLE_HEAL
                else -> return false
            }
        var used = false
        if (horse.health < data.maxHealth) {
            horse.health = (horse.health + heal).coerceAtMost(data.maxHealth.toFloat())
            used = true
        }
        if (data.type == null && data.breedCooldownMs <= 0 && data.loveRemainingMs <= 0) {
            data.loveRemainingMs = LOVE_MS
            showHearts(horse)
            used = true
        }
        return used
    }

    /** Ridden ground speed of [horse] in blocks per second. */
    fun topSpeed(horse: LivingEntity): Double = horse.getAttributeValue(Attribute.MOVEMENT_SPEED) * BLOCKS_PER_SECOND_PER_SPEED

    fun isSaddled(horse: EntityCreature): Boolean = horses[horse]?.saddled == true

    /** Returns true when a saddle was put on the horse. */
    fun saddle(horse: EntityCreature): Boolean {
        val data = horses[horse] ?: return false
        if (data.saddled) return false
        data.saddled = true
        horse.navigator.setPathTo(null)
        horse.setEquipment(EquipmentSlot.SADDLE, ItemStack.of(Material.SADDLE))
        // Saved now so a crash can't separate the saddle from the player's saved inventory.
        save()
        return true
    }

    /** Returns true when a saddle was taken off the horse. */
    fun unsaddle(horse: EntityCreature): Boolean {
        val data = horses[horse] ?: return false
        if (!data.saddled || horse.hasPassenger()) return false
        data.saddled = false
        horse.setEquipment(EquipmentSlot.SADDLE, ItemStack.AIR)
        save()
        return true
    }

    enum class MountResult {
        MOUNTED,
        NO_SADDLE,
        OCCUPIED,
        COOLDOWN,
        RESTRICTED,
    }

    fun mount(
        player: Player,
        horse: EntityCreature,
    ): MountResult {
        val data = horses[horse] ?: return MountResult.OCCUPIED
        if (!data.saddled) return MountResult.NO_SADDLE
        if (horse.hasPassenger() || player.vehicle != null) return MountResult.OCCUPIED
        if (rideRestriction(player) != null) return MountResult.RESTRICTED
        if (mountCooldownMillis(player) > 0) return MountResult.COOLDOWN
        horse.velocity = Vec.ZERO
        setClientControlled(horse, true)
        horse.addPassenger(player)
        data.rider = player
        return MountResult.MOUNTED
    }

    /**
     * The rider's client simulates a ridden horse. Server gravity would drag it down between its
     * moves and the periodic zero-velocity sync would reset the client's momentum, so both are off
     * while ridden. The no-gravity metadata flag can't be used: it reaches the client and leaves
     * the horse floating, slow and unable to jump.
     */
    private fun setClientControlled(
        horse: EntityCreature,
        controlled: Boolean,
    ) {
        horse.aerodynamics = horse.aerodynamics.withGravity(if (controlled) 0.0 else GRAVITY)
        horse.synchronizationTicks = if (controlled) Int.MAX_VALUE.toLong() else ServerFlag.ENTITY_SYNCHRONIZATION_TICKS.toLong()
        horse.synchronizeNextTick()
    }

    /** [land] puts the player down at the horse; pass false when they are already on their way elsewhere. */
    fun dismount(
        player: Player,
        land: Boolean = true,
    ) {
        val horse = player.vehicle as? EntityCreature ?: return
        val data = horses[horse] ?: return
        horse.removePassenger(player)
        riderLeft(horse, data, land)
    }

    /**
     * Riders can leave without [dismount], e.g. by entering a vehicle or when the anticheat sets them back.
     * Checked every tick, as the teleport in [riderLeft] would pull back a player who already walked away.
     */
    private fun releaseLostRiders() {
        horses.forEach { (horse, data) ->
            val rider = data.rider ?: return@forEach
            if (rider.vehicle !== horse) riderLeft(horse, data)
        }
    }

    /** Grim throws a rider off as soon as they reach a chunk their client does not have, so stop the horse before it. */
    private fun holdAtUnloadedChunks() {
        horses.forEach { (horse, data) ->
            val instance = horse.instance ?: return@forEach
            val ahead = horse.position.withPitch(0f).direction()
            val hold = data.rider != null && LOADED_AHEAD.any { !instance.isChunkLoaded(horse.position.add(ahead.mul(it))) }
            val speed = horse.getAttribute(Attribute.MOVEMENT_SPEED)
            if (hold == UNLOADED_AHEAD in speed.modifiers()) return@forEach
            if (hold) speed.addModifier(UNLOADED_AHEAD) else speed.removeModifier(UNLOADED_AHEAD)
        }
    }

    private fun throwOffRestrictedRiders() {
        horses.values.forEach { data ->
            val rider = data.rider ?: return@forEach
            val reason = rideRestriction(rider) ?: return@forEach
            dismount(rider)
            rider.sendMessage(reason)
        }
    }

    /**
     * Minestom only tells a new viewer who rides a horse when both come into view together. When one
     * appears before the other, the rider would stand beside or inside the horse.
     */
    private fun seatRiders() {
        horses.forEach { (horse, data) ->
            val rider = data.rider ?: return@forEach
            if (rider.vehicle !== horse) return@forEach
            val viewers = horse.viewers.filterTo(HashSet()) { it in rider.viewers }
            val packet = SetPassengersPacket(horse.entityId, horse.passengers.map { it.entityId })
            viewers.forEach { viewer ->
                if (viewer in data.seatedFor) return@forEach
                viewer.sendPacket(packet)
                // The first copy arrives before the rider's equipment, so an item in use would show as an empty hand.
                viewer.sendPacket(rider.metadataPacket)
            }
            data.seatedFor = viewers
        }
    }

    /** A respawning client drops every entity without the server's viewers changing, so its riders need seating again. */
    fun reseatFor(viewer: Player) {
        horses.values.forEach { it.seatedFor -= viewer }
    }

    /** Also runs when the rider left some other way, e.g. by dying or with their horse. */
    private fun riderLeft(
        horse: EntityCreature,
        data: HorseData,
        land: Boolean = true,
    ) {
        val player = data.rider ?: return
        data.rider = null
        data.seatedFor = emptySet()
        setClientControlled(horse, false)
        if (player.openInventory is StatsInventory) player.closeInventory()
        // Like vehicle exits, the teleport tells movement checks the rider moved with the horse.
        if (land && player.isOnline && !player.isDead) player.teleport(horse.position.withView(player.position.yaw, player.position.pitch))
        blockMounting(player)
    }

    /** Never shortens a longer block. */
    fun blockMounting(
        player: Player,
        millis: Long = MOUNT_COOLDOWN_MS,
    ) {
        mountBlockedUntil.merge(player.uuid, System.currentTimeMillis() + millis, ::maxOf)
    }

    fun mountCooldownMillis(player: Player): Long {
        val until = mountBlockedUntil[player.uuid] ?: return 0
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0) mountBlockedUntil.remove(player.uuid, until)
        return remaining.coerceAtLeast(0)
    }

    fun forget(player: Player) {
        mountBlockedUntil.remove(player.uuid)
    }

    /** Drops the saddle and vanilla leather of a horse that died. */
    fun onDeath(horse: EntityCreature) {
        val data = horses.remove(horse) ?: return
        riderLeft(horse, data)
        val instance = horse.instance ?: return
        val position = horse.position
        if (data.saddled) Items.spawn(instance, position, ItemStack.of(Material.SADDLE))
        val leather = Random.nextInt(3)
        if (leather > 0) Items.spawn(instance, position, ItemStack.of(Material.LEATHER, leather))
        // Saved now so a crash can't bring the horse back next to the saddle it dropped.
        save()
    }

    // ================
    // STATS
    // ================

    private class StatsInventory : Inventory(InventoryType.CHEST_1_ROW, Component.text("Horse"))

    fun isStatsInventory(inventory: AbstractInventory): Boolean = inventory is StatsInventory

    /** Shows a horse's stats in a read-only row above the player's own inventory. */
    fun openStats(
        player: Player,
        horse: EntityCreature,
    ) {
        val data = horses[horse] ?: return
        val inventory = StatsInventory()
        // Filling the row leaves shift-clicks nowhere to put the rider's items.
        val filler = ItemStack.of(Material.GRAY_STAINED_GLASS_PANE).withCustomName(Component.empty())
        repeat(inventory.size) { inventory.setItemStack(it, filler) }
        inventory.setItemStack(
            4,
            ItemStack
                .of(Material.SADDLE)
                .withCustomName(Component.text(data.type?.displayName ?: "Horse", NamedTextColor.GOLD))
                .withLore(
                    listOf(
                        "Health: %.1f / %.1f".format(horse.health, data.maxHealth),
                        "Speed: %.1f blocks/s".format(data.speed * BLOCKS_PER_SECOND_PER_SPEED),
                        "Jump: %.1f blocks".format(jumpHeight(data.jump)),
                    ).map { Component.text(it, NamedTextColor.GRAY) },
                ),
        )
        player.openInventory(inventory)
    }

    /** Peak height of a full-power jump, stepping vanilla's per-tick jump physics. */
    private fun jumpHeight(strength: Double): Double {
        var velocity = strength
        var height = 0.0
        while (velocity > 0) {
            height += velocity
            velocity = (velocity - GRAVITY) * 0.98
        }
        return height
    }

    // ================
    // BREEDING
    // ================

    private fun tick() {
        horses.keys.removeIf { it.isRemoved }
        horses.forEach { (horse, data) ->
            if (data.breedCooldownMs > 0) data.breedCooldownMs = (data.breedCooldownMs - TICK_MS).coerceAtLeast(0)
            if (data.loveRemainingMs > 0) {
                data.loveRemainingMs = (data.loveRemainingMs - TICK_MS).coerceAtLeast(0)
                showHearts(horse)
            }
            if (data.isRoaming && Random.nextDouble() < WILD_WANDER_CHANCE) wander(horse)
        }
        if (spawnWildHorses) world.players.forEach(::spawnWildHerd)

        val inLove = horses.entries.filter { (horse, data) -> data.loveRemainingMs > 0 && !horse.isDead }
        val bred = HashSet<EntityCreature>()
        for ((horse, data) in inLove) {
            if (horse in bred) continue
            // Caps farms: crowded horses stay in love without breeding.
            if (isCrowded(horse)) continue
            val partner =
                inLove.firstOrNull { (other, _) ->
                    other !== horse &&
                        other !in bred &&
                        other.instance === horse.instance &&
                        other.position.distance(horse.position) <= BREED_RANGE
                } ?: continue
            bred += horse
            bred += partner.key
            breed(horse, data, partner.key, partner.value)
        }
    }

    private fun isCrowded(horse: EntityCreature): Boolean =
        horses.keys.count { it.instance === horse.instance && it.position.distance(horse.position) <= CROWD_RANGE } >= CROWD_LIMIT

    private fun breed(
        first: EntityCreature,
        firstData: HorseData,
        second: EntityCreature,
        secondData: HorseData,
    ) {
        val instance = first.instance ?: return
        listOf(firstData, secondData).forEach {
            it.loveRemainingMs = 0
            it.breedCooldownMs = BREED_COOLDOWN_MS
        }
        val offspring =
            HorseData(
                maxHealth = offspringStat(firstData.maxHealth, secondData.maxHealth, HEALTH_RANGE),
                speed = offspringStat(firstData.speed, secondData.speed, SPEED_RANGE),
                jump = offspringStat(firstData.jump, secondData.jump, JUMP_RANGE),
                variant = inherit(firstData.variant, secondData.variant, HorseMeta.Variant.entries),
                marking = inherit(firstData.marking, secondData.marking, HorseMeta.Marking.entries),
            )
        // The midpoint between the parents can be inside a wall.
        spawn(instance, first.position, offspring, offspring.maxHealth.toFloat())
        showHearts(first)
        showHearts(second)
        save()
    }

    /** Vanilla's offspring formula: the parents' average plus a spread that narrows as they agree. */
    private fun offspringStat(
        first: Double,
        second: Double,
        range: ClosedFloatingPointRange<Double>,
    ): Double {
        val a = first.coerceIn(range)
        val b = second.coerceIn(range)
        val spread = abs(a - b) + (range.endInclusive - range.start) * 0.3
        val offset = (Random.nextDouble() + Random.nextDouble() + Random.nextDouble()) / 3.0 - 0.5
        val value = (a + b) / 2.0 + spread * offset
        val bounced =
            when {
                value > range.endInclusive -> 2 * range.endInclusive - value
                value < range.start -> 2 * range.start - value
                else -> value
            }
        return bounced.coerceIn(range)
    }

    // Like vanilla, each trait comes from a parent most of the time and is random otherwise.
    private fun <T> inherit(
        first: T,
        second: T,
        all: List<T>,
    ): T =
        when (Random.nextInt(9)) {
            in 0..3 -> first
            in 4..7 -> second
            else -> all.random()
        }

    private fun showHearts(horse: EntityCreature) {
        val instance = horse.instance ?: return
        val position = horse.position.add(0.0, horse.eyeHeight + 0.5, 0.0)
        instance.sendGroupedPacket(ParticlePacket(Particle.HEART, position, Vec(0.4, 0.3, 0.4), 0f, 2))
    }

    // ================
    // WILD HORSES
    // ================

    private fun wander(horse: EntityCreature) {
        val instance = horse.instance ?: return
        val center = horse.chunkKey()
        val around = -WILD_LOADED_CHUNKS..WILD_LOADED_CHUNKS
        if (around.any { x -> around.any { z -> !instance.isChunkLoaded(center.x + x, center.z + z) } }) return

        fun offset() = Random.nextDouble(-WILD_WANDER_RANGE, WILD_WANDER_RANGE)
        val target = horse.position.add(offset(), 0.0, offset())
        horse.navigator.setPathTo(target, horse.boundingBox.width(), WILD_PATH_RANGE, WILD_PATH_RANGE, null)
    }

    private fun spawnWildHerd(player: Player) {
        if (player.gameMode == GameMode.SPECTATOR || Random.nextDouble() >= WILD_SPAWN_CHANCE) return
        val center = player.position
        val nearby = horses.count { (horse, data) -> data.isRoaming && horse.position.distance(center) <= WILD_CROWD_RANGE }
        if (nearby > 0) return

        val angle = Random.nextDouble(2 * PI)
        val distance = Random.nextDouble(WILD_MIN_DISTANCE, WILD_MAX_DISTANCE)
        val x = center.x + cos(angle) * distance
        val z = center.z + sin(angle) * distance
        repeat(Random.nextInt(2, WILD_HERD_LIMIT + 1)) {
            val position = grassAt(x + Random.nextDouble(-4.0, 4.0), z + Random.nextDouble(-4.0, 4.0)) ?: return@repeat
            spawnTyped(world, position, HorseType.WILD)
        }
    }

    /** Where a horse can stand on open grass at ([x], [z]), or null. */
    private fun grassAt(
        x: Double,
        z: Double,
    ): Pos? {
        val blockX = floor(x).toInt()
        val blockZ = floor(z).toInt()
        val chunk = world.getChunk(Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16))?.takeIf { it.isLoaded } ?: return null
        val ground = chunk.motionBlockingHeightmap().getHeight(Math.floorMod(blockX, 16), Math.floorMod(blockZ, 16))
        if (!world.getBlock(blockX, ground, blockZ).compare(Block.GRASS_BLOCK)) return null
        return Pos(blockX + 0.5, ground + 1.0, blockZ + 0.5, Random.nextDouble(360.0).toFloat(), 0f)
    }

    // ================
    // PUSHING
    // ================

    // Like vanilla mobs, so a newborn isn't stuck inside its parent and players can move horses aside.
    private fun pushApart() {
        horses.keys.forEach { horse ->
            if (horse.hasPassenger() || horse.isRemoved) return@forEach
            val instance = horse.instance ?: return@forEach
            var pushX = 0.0
            var pushZ = 0.0
            instance.getNearbyEntities(horse.position, HORSE_SPACING).forEach { other ->
                val spacing =
                    when {
                        other === horse -> return@forEach
                        horses.containsKey(other) -> HORSE_SPACING
                        other is Player && other.vehicle == null && other.gameMode != GameMode.SPECTATOR -> PLAYER_SPACING
                        else -> return@forEach
                    }
                val dx = horse.position.x - other.position.x
                val dz = horse.position.z - other.position.z
                val distance = hypot(dx, dz)
                if (distance >= spacing) return@forEach
                // Exactly stacked horses, like a newborn on its parent, split in a random direction.
                val angle = if (distance < 1e-3) Random.nextDouble(2 * PI) else atan2(dz, dx)
                pushX += cos(angle) * (spacing - distance)
                pushZ += sin(angle) * (spacing - distance)
            }
            if (pushX == 0.0 && pushZ == 0.0) return@forEach
            val speed = hypot(pushX, pushZ) * PUSH_STRENGTH
            val scale = speed.coerceAtMost(MAX_PUSH_SPEED) / speed * PUSH_STRENGTH
            horse.velocity = Vec(pushX * scale, horse.velocity.y, pushZ * scale)
        }
    }

    // ================
    // PERSISTENCE
    // ================

    /** Takes horses about to be removed with their chunk out of the world until it loads again. */
    fun onChunkUnload(
        instance: Instance,
        chunkX: Int,
        chunkZ: Int,
    ) {
        if (instance !== world) return
        horses.entries
            .filter { (horse, _) -> horse.instance === instance && horse.chunkKey() == ChunkKey(chunkX, chunkZ) }
            .forEach { (horse, data) ->
                horses.remove(horse)
                horse.passengers.forEach(horse::removePassenger)
                riderLeft(horse, data)
                if (data.isRoaming) return@forEach
                dormant.getOrPut(ChunkKey(chunkX, chunkZ)) { mutableListOf() }.add(snapshot(horse, data))
            }
    }

    fun onChunkLoad(
        instance: Instance,
        chunkX: Int,
        chunkZ: Int,
    ) {
        if (instance !== world) return
        // Anvil loads chunks on virtual threads, so spawn on the next tick like ItemFrames does.
        // Horses stay dormant until then in case the chunk unloads again first.
        ModuleScheduler.scheduleNextTick {
            if (instance.isChunkLoaded(chunkX, chunkZ)) dormant.remove(ChunkKey(chunkX, chunkZ))?.forEach(::restore)
        }
    }

    fun prepareForShutdown() {
        horses.keys.forEach { horse ->
            horse.passengers.filterIsInstance<Player>().forEach(::dismount)
        }
    }

    fun save() {
        if (!::file.isInitialized) return
        val live =
            horses.entries
                .filter { (horse, data) ->
                    horse.instance === world && !horse.isDead && !data.isRoaming
                }.map { (h, d) -> snapshot(h, d) }
        val saved = SavedHorses(FORMAT_VERSION, live + dormant.values.flatMap { it.toList() })
        AtomicFiles.write(file, preservePermissions = true) { writer -> writer.write(Json.encodeToString(saved)) }
    }

    fun shutdown() {
        tickTask?.cancel()
        tickTask = null
        pushTask?.cancel()
        pushTask = null
        horses.keys.forEach { horse ->
            horse.passengers.forEach(horse::removePassenger)
            horse.remove()
        }
        horses.clear()
        dormant.clear()
        mountBlockedUntil.clear()
        spawnWildHorses = false
        rideRestriction = { null }
    }

    private fun load() {
        if (!Files.exists(file)) return
        val saved =
            try {
                // Saves from older versions may still have fields that were removed since.
                Json { ignoreUnknownKeys = true }.decodeFromString<SavedHorses>(Files.readString(file))
            } catch (exception: Exception) {
                throw IllegalStateException("Failed to load horses from $file", exception)
            }
        require(saved.version == FORMAT_VERSION) { "Unsupported horse save version ${saved.version} in $file" }
        saved.horses.forEach { horse ->
            if (!horse.x.isFinite() || !horse.y.isFinite() || !horse.z.isFinite()) {
                System.err.println("Ignoring horse with an invalid position in $file")
                return@forEach
            }
            val key = ChunkKey(Math.floorDiv(floor(horse.x).toInt(), 16), Math.floorDiv(floor(horse.z).toInt(), 16))
            if (world.isChunkLoaded(key.x, key.z)) {
                restore(horse)
            } else {
                dormant.getOrPut(key) { mutableListOf() }.add(horse)
            }
        }
    }

    private fun restore(saved: SavedHorse) {
        val marking = HorseMeta.Marking.entries.firstOrNull { it.name == saved.marking } ?: HorseMeta.Marking.NONE
        val type = HorseType.fromName(saved.type)
        val data =
            type?.let { typedData(it, marking, saved.saddled) } ?: HorseData(
                maxHealth = saved.maxHealth.coerceIn(HEALTH_RANGE),
                speed = saved.speed.coerceIn(SPEED_RANGE),
                jump = saved.jump.coerceIn(JUMP_RANGE),
                variant = HorseMeta.Variant.entries.firstOrNull { it.name == saved.variant } ?: HorseMeta.Variant.BROWN,
                marking = marking,
                saddled = saved.saddled,
                breedCooldownMs = saved.breedCooldownMs.coerceIn(0, BREED_COOLDOWN_MS),
            )
        spawn(world, Pos(saved.x, saved.y, saved.z, saved.yaw, 0f), data, saved.health)
    }

    private fun snapshot(
        horse: EntityCreature,
        data: HorseData,
    ): SavedHorse {
        val position = horse.position
        return SavedHorse(
            x = position.x,
            y = position.y,
            z = position.z,
            yaw = position.yaw,
            health = horse.health,
            maxHealth = data.maxHealth,
            speed = data.speed,
            jump = data.jump,
            variant = data.variant.name,
            marking = data.marking.name,
            saddled = data.saddled,
            breedCooldownMs = data.breedCooldownMs,
            type = data.type?.name,
        )
    }

    private fun EntityCreature.chunkKey() = ChunkKey(Math.floorDiv(position.blockX(), 16), Math.floorDiv(position.blockZ(), 16))
}
