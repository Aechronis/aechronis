package net.aechronis.vanilla.managers

import net.aechronis.server.io.SavedItems
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.Vanilla
import net.kyori.adventure.key.Key
import net.kyori.adventure.nbt.BinaryTag
import net.kyori.adventure.nbt.BinaryTagTypes
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.kyori.adventure.sound.Sound
import net.minestom.server.MinecraftServer
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.entity.EntityAttackEvent
import net.minestom.server.event.instance.InstanceChunkLoadEvent
import net.minestom.server.event.instance.InstanceChunkUnloadEvent
import net.minestom.server.event.player.PlayerEntityInteractEvent
import net.minestom.server.event.player.PlayerUseItemOnBlockEvent
import net.minestom.server.instance.Chunk
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.network.packet.server.play.EntityEquipmentPacket
import net.minestom.server.tag.Tag
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/** Decorative armor stands. Only creative players can place, dress or break them. */
object ArmorStands {
    private val standsTag: Tag<BinaryTag> = Tag.NBT("aechronis:armor_stands")
    private val stands: MutableSet<ArmorStand> = ConcurrentHashMap.newKeySet()
    private val changedChunks: MutableSet<Chunk> = ConcurrentHashMap.newKeySet()

    // A plain Entity, not a LivingEntity, so weapons and explosions ignore it. Equipment is sent by hand instead.
    private class ArmorStand : Entity(EntityType.ARMOR_STAND) {
        private val equipment = EnumMap<EquipmentSlot, ItemStack>(EquipmentSlot::class.java)

        /** Holds an item that could not be read, so the stand cannot be changed and its saved record stays as it is. */
        var locked = false

        init {
            setHasPhysics(false)
            setNoGravity(true)
            // Stands never move. Int.MAX_VALUE, not Long.MAX_VALUE: ticks + Long.MAX_VALUE overflows and syncs every tick.
            synchronizationTicks = Int.MAX_VALUE.toLong()
        }

        operator fun get(slot: EquipmentSlot): ItemStack = equipment[slot] ?: ItemStack.AIR

        operator fun set(
            slot: EquipmentSlot,
            item: ItemStack,
        ) {
            equipment[slot] = item
            sendPacketToViewers(EntityEquipmentPacket(entityId, mapOf(slot to item)))
        }

        // Never moves, so skip the collision work Minestom does every tick even without physics.
        override fun movementTick() = Unit

        // Runs on every removal, so stands deleted by other code such as WorldEdit leave the save too.
        override fun despawn() {
            if (!stands.remove(this)) return
            println("[ArmorStands] Removed stand at ${position.x}, ${position.y}, ${position.z}")
            if (!locked) updateSave(instance, position, null)
        }

        override fun updateNewViewer(player: Player) {
            super.updateNewViewer(player)
            if (equipment.isNotEmpty()) player.sendPacket(EntityEquipmentPacket(entityId, equipment.toMap()))
        }
    }

    fun init() {
        Vanilla.eventNode.addListener(PlayerUseItemOnBlockEvent::class.java, ::onUseOnBlock)
        Vanilla.eventNode.addListener(PlayerEntityInteractEvent::class.java, ::onInteract)
        Vanilla.eventNode.addListener(EntityAttackEvent::class.java, ::onAttack)
        Vanilla.eventNode.addListener(InstanceChunkLoadEvent::class.java, ::onChunkLoad)
        Vanilla.eventNode.addListener(InstanceChunkUnloadEvent::class.java, ::onChunkUnload)
        // On the next tick, once Vanilla has attached the listeners, so a chunk that loads in between is not missed.
        ModuleScheduler.scheduleNextTick {
            MinecraftServer.getInstanceManager().instances.forEach { instance -> instance.chunks.forEach(::restore) }
        }
    }

    fun shutdown() {
        // Untrack first: removing a tracked stand also deletes it from the save.
        val removed = stands.toList()
        stands.clear()
        removed.forEach(Entity::remove)
    }

    private fun onUseOnBlock(event: PlayerUseItemOnBlockEvent) {
        if (event.itemStack.material() != Material.ARMOR_STAND) return
        val player = event.player
        if (player.gameMode != GameMode.CREATIVE) {
            // The client already used up the item on its side.
            player.inventory.update()
            return
        }
        if (event.blockFace == BlockFace.BOTTOM) return
        val instance = player.instance ?: return

        val clicked = BlockVec(event.position)
        val replaces = instance.getBlock(clicked).registry()?.isReplaceable == true
        val position =
            landingPosition(instance, if (replaces) clicked else clicked.relative(event.blockFace), player.position.yaw) ?: return
        if (stands.any { it.instance === instance && it.position.distanceSquared(position) < 0.25 }) return
        if (!ItemFrames.hasAccess(player, BlockVec(position), ItemFrames.FrameAction.PLACE)) return

        val stand = ArmorStand()
        stand.setInstance(instance, position)
        stands += stand
        save(stand)
        playSound(instance, position, "entity.armor_stand.place")
    }

    /** Vanilla stands fall when placed over air, so this puts one straight on the ground below [target]. */
    private fun landingPosition(
        instance: Instance,
        target: BlockVec,
        playerYaw: Float,
    ): Pos? {
        val x = target.blockX()
        val z = target.blockZ()
        var y = target.blockY()
        val minY = instance.cachedDimensionType.minY()
        while (y > minY && !instance.getBlock(x, y - 1, z).solid()) y--
        if (y <= minY || (y..maxOf(y + 1, target.blockY())).any { instance.getBlock(x, it, z).solid() }) return null
        val groundHeight =
            instance
                .getBlock(x, y - 1, z)
                .registry()
                ?.collisionShape()
                ?.relativeEnd()
                ?.y() ?: 1.0
        // Faces the player, snapped to 45 degrees like vanilla.
        val yaw = floor((playerYaw + 180f + 22.5f) / 45f) * 45f
        return Pos(x + 0.5, y - 1 + groundHeight, z + 0.5, yaw, 0f)
    }

    private fun onInteract(event: PlayerEntityInteractEvent) {
        val stand = event.target as? ArmorStand ?: return
        val player = event.player
        if (stand.locked || event.hand != PlayerHand.MAIN || player.gameMode != GameMode.CREATIVE) return
        if (!ItemFrames.hasAccess(player, BlockVec(stand.position), ItemFrames.FrameAction.INTERACT)) return

        val held = player.itemInMainHand
        if (held.isAir) {
            val slot = clickedSlot(stand, event.interactPosition.y()) ?: return
            player.itemInMainHand = stand[slot]
            stand[slot] = ItemStack.AIR
        } else {
            // Custom armor carries the same component as vanilla armor.
            val slot = held.get(DataComponents.EQUIPPABLE)?.slot()?.takeIf { it in EquipmentSlot.armors() } ?: return
            val worn = stand[slot]
            if (!worn.isAir && held.amount() > 1) return
            stand[slot] = held.withAmount(1)
            if (!worn.isAir) player.itemInMainHand = worn
        }
        save(stand)
    }

    /** The worn piece at height [y] above the stand's feet, using vanilla's overlapping ranges. */
    private fun clickedSlot(
        stand: ArmorStand,
        y: Double,
    ): EquipmentSlot? =
        when {
            y >= 0.1 && y < 0.55 && !stand[EquipmentSlot.BOOTS].isAir -> EquipmentSlot.BOOTS
            y >= 0.9 && y < 1.6 && !stand[EquipmentSlot.CHESTPLATE].isAir -> EquipmentSlot.CHESTPLATE
            y >= 0.4 && y < 1.2 && !stand[EquipmentSlot.LEGGINGS].isAir -> EquipmentSlot.LEGGINGS
            y >= 1.6 && !stand[EquipmentSlot.HELMET].isAir -> EquipmentSlot.HELMET
            else -> null
        }

    private fun onAttack(event: EntityAttackEvent) {
        val stand = event.target as? ArmorStand ?: return
        val player = event.entity as? Player ?: return
        if (stand.locked || player.gameMode != GameMode.CREATIVE) return
        val position = stand.position
        if (!ItemFrames.hasAccess(player, BlockVec(position), ItemFrames.FrameAction.BREAK)) return
        val instance = stand.instance ?: return
        stand.remove()
        playSound(instance, position, "entity.armor_stand.break")
    }

    private fun onChunkLoad(event: InstanceChunkLoadEvent) {
        val chunk = event.chunk
        if (savedStands(chunk) == null) return
        // Anvil loads chunks on virtual threads, so spawn on the next tick like ItemFrames does.
        ModuleScheduler.scheduleNextTick {
            if (event.instance.getChunk(chunk.chunkX, chunk.chunkZ) === chunk) restore(chunk)
        }
    }

    // Minestom removes the entities with their chunk; its tag brings them back on the next load.
    private fun onChunkUnload(event: InstanceChunkUnloadEvent) {
        // Untracked before the removal, so they stay in the save.
        stands.removeIf { it.instance === event.instance && it.isIn(event.chunkX, event.chunkZ) }
    }

    private fun Entity.isIn(
        chunkX: Int,
        chunkZ: Int,
    ) = position.chunkX() == chunkX && position.chunkZ() == chunkZ

    private fun save(stand: ArmorStand) {
        val position = stand.position
        val record =
            CompoundBinaryTag
                .builder()
                .putDouble("x", position.x)
                .putDouble("y", position.y)
                .putDouble("z", position.z)
                .putFloat("yaw", position.yaw)
        EquipmentSlot.armors().forEach { slot ->
            if (!stand[slot].isAir) record.put(slot.nbtName(), stand[slot].toItemNBT())
        }
        updateSave(stand.instance, position, record.build())
    }

    /** Replaces only the record at [position], or deletes it, so other stands in the chunk are never touched. */
    private fun updateSave(
        instance: Instance?,
        position: Pos,
        record: CompoundBinaryTag?,
    ) {
        val chunk = instance?.getChunkAt(position) ?: return
        val records = savedStands(chunk).orEmpty().filter { !it.position().samePoint(position) } + listOfNotNull(record)
        val saved = if (records.isEmpty()) null else ListBinaryTag.listBinaryTag(BinaryTagTypes.COMPOUND, records)
        writeTag(chunk, saved)
        changedChunks += chunk
    }

    /**
     * Minestom caches a chunk's tags without a lock, so a world save reading them during a write can leave
     * the old value cached. Writing changed chunks again right before each save clears that cache.
     */
    fun saveCheckpoint() {
        changedChunks.toList().forEach { chunk ->
            changedChunks -= chunk
            if (chunk.isLoaded) writeTag(chunk, chunk.getTag(standsTag))
        }
    }

    private fun writeTag(
        chunk: Chunk,
        value: BinaryTag?,
    ) {
        chunk.lockWriteLock()
        try {
            chunk.setTag(standsTag, value)
        } finally {
            chunk.unlockWriteLock()
        }
    }

    private fun CompoundBinaryTag.position() = Pos(getDouble("x"), getDouble("y"), getDouble("z"), getFloat("yaw"), 0f)

    private fun savedStands(chunk: Chunk): List<CompoundBinaryTag>? {
        chunk.lockReadLock()
        try {
            return (chunk.getTag(standsTag) as? ListBinaryTag)?.filterIsInstance<CompoundBinaryTag>()
        } finally {
            chunk.unlockReadLock()
        }
    }

    private fun restore(chunk: Chunk) {
        val records = savedStands(chunk) ?: return
        if (!chunk.isLoaded) return
        records.forEach { record ->
            val position = record.position()
            if (stands.any { it.instance === chunk.instance && it.position.samePoint(position) }) return@forEach
            val stand = ArmorStand()
            EquipmentSlot.armors().forEach { slot ->
                if (record.get(slot.nbtName()) == null) return@forEach
                runCatching { stand[slot] = SavedItems.decode(record.getCompound(slot.nbtName())) }.onFailure { error ->
                    stand.locked = true
                    System.err.println("[ArmorStands] Could not read an item at $position, stand locked: ${error.message}")
                }
            }
            stand.setInstance(chunk.instance, position)
            stands += stand
        }
    }

    private fun playSound(
        instance: Instance,
        position: Pos,
        sound: String,
    ) = instance.playSound(Sound.sound(Key.key(sound), Sound.Source.BLOCK, 1f, 1f), position)
}
