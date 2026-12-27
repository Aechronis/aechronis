package net.aechronis.vanilla.managers

import net.aechronis.server.io.SavedItems
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.utils.events.BlockLogAction
import net.aechronis.utils.events.logPlayerBlockChange
import net.aechronis.vanilla.Vanilla
import net.kyori.adventure.nbt.BinaryTag
import net.kyori.adventure.nbt.BinaryTagTypes
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.entity.metadata.other.ItemFrameMeta
import net.minestom.server.event.entity.EntityAttackEvent
import net.minestom.server.event.instance.InstanceChunkLoadEvent
import net.minestom.server.event.instance.InstanceChunkUnloadEvent
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerEntityInteractEvent
import net.minestom.server.event.player.PlayerUseItemOnBlockEvent
import net.minestom.server.instance.Chunk
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.tag.Tag
import net.minestom.server.utils.Rotation
import java.util.concurrent.ConcurrentHashMap

object ItemFrames {
    private const val FRAME_DATA = "aechronis:item_frames"

    // Vanilla places the frame in the adjacent block, 0.46875 blocks back from its centre.
    // Measured from the support block's centre, that is 1 - 0.46875 blocks towards its clicked face.
    private const val FRAME_OFFSET_FROM_SUPPORT = 0.53125

    private val frameAnchorsTag: Tag<BinaryTag> = Tag.NBT("aechronis:item_frame_anchors")

    private data class Frame(
        val instance: Instance,
        val support: BlockVec,
        val face: BlockFace,
        val glowing: Boolean,
        /** Item NBT that could not be read. It is saved back as it is, and the frame cannot be changed or broken. */
        val unreadableItem: CompoundBinaryTag? = null,
    )

    private data class FrameKey(
        val instance: Instance,
        val support: BlockVec,
        val face: BlockFace,
    )

    private val frames = ConcurrentHashMap<Entity, Frame>()
    private val framesByAnchor = ConcurrentHashMap<FrameKey, Entity>()

    @Volatile
    private var accessChecker: ((Player, BlockVec, FrameAction) -> Boolean)? = null

    /** Called when a player starts viewing a frame that holds an item, and when an item is inserted. */
    @Volatile
    var viewerHook: ((Player, ItemStack) -> Unit)? = null

    enum class FrameAction { PLACE, INTERACT, BREAK }

    fun setAccessChecker(checker: ((Player, BlockVec, FrameAction) -> Boolean)?) {
        accessChecker = checker
    }

    internal fun hasAccess(
        player: Player,
        support: BlockVec,
        action: FrameAction,
    ) = accessChecker?.invoke(player, support, action) ?: true

    fun init() {
        Vanilla.eventNode.addListener(PlayerUseItemOnBlockEvent::class.java, ::onUseOnBlock)
        Vanilla.eventNode.addListener(PlayerEntityInteractEvent::class.java, ::onInteract)
        Vanilla.eventNode.addListener(EntityAttackEvent::class.java, ::onAttack)
        Vanilla.eventNode.addListener(PlayerBlockBreakEvent::class.java, ::onSupportBreak)
        // Anvil loads chunks on virtual threads. Restore this chunk's indexed frame anchors
        // on the next instance tick.
        Vanilla.eventNode.addListener(InstanceChunkLoadEvent::class.java, ::onChunkLoad)
        Vanilla.eventNode.addListener(InstanceChunkUnloadEvent::class.java, ::onChunkUnload)
        MinecraftServer.getInstanceManager().instances.forEach { instance ->
            instance.chunks.filter(Chunk::isLoaded).forEach { chunk ->
                restoreAnchors(chunk, indexedAnchors(chunk))
            }
        }
    }

    fun shutdown() {
        frames.keys.toList().forEach(Entity::remove)
        frames.clear()
        framesByAnchor.clear()
    }

    private fun onUseOnBlock(event: PlayerUseItemOnBlockEvent) {
        val glowing = event.itemStack.material() == Material.GLOW_ITEM_FRAME
        if (!glowing && event.itemStack.material() != Material.ITEM_FRAME) return
        val instance = event.player.instance ?: return
        if (event.player.gameMode == GameMode.SPECTATOR) return
        val support = BlockVec(event.position)
        if (!instance.getBlock(support).solid()) return
        val key = FrameKey(instance, support, event.blockFace)
        if (framesByAnchor.containsKey(key)) return
        if (!hasAccess(event.player, support, FrameAction.PLACE)) return

        val entity = createFrameEntity(glowing, event.blockFace)
        val position = framePosition(support, event.blockFace)
        val frame = Frame(instance, support, event.blockFace, glowing)
        if (framesByAnchor.putIfAbsent(key, entity) != null) return
        entity.setInstance(instance, position)
        frames[entity] = frame
        saveAnchor(frame, event.player)
        if (event.player.gameMode != GameMode.CREATIVE) consume(event.player, event.hand, event.itemStack)
    }

    private fun onInteract(event: PlayerEntityInteractEvent) {
        val frame = frames[event.target] ?: return
        if (frame.unreadableItem != null || !hasAccess(event.player, frame.support, FrameAction.INTERACT)) return
        val entity = event.target
        val meta = entity.entityMeta as? ItemFrameMeta ?: return
        val held = event.player.getItemInHand(event.hand)
        if (meta.item.isAir && !held.isAir) {
            meta.item = held.withAmount(1)
            viewerHook?.let { hook -> entity.viewers.forEach { hook(it, meta.item) } }
            if (event.player.gameMode != GameMode.CREATIVE) {
                event.player.setItemInHand(event.hand, held.withAmount(held.amount() - 1))
            }
        } else if (!meta.item.isAir) {
            meta.rotation = meta.rotation.rotateClockwise()
        }
        saveAnchor(frame, event.player)
    }

    private fun onAttack(event: EntityAttackEvent) {
        val frame = frames[event.target] ?: return
        if (frame.unreadableItem != null) return
        val attacker = event.entity as? Player
        if (attacker != null && !hasAccess(attacker, frame.support, FrameAction.BREAK)) return
        removeFrame(event.target, attacker)
    }

    private fun removeFrame(
        entity: Entity,
        player: Player?,
    ) {
        val frame = frames.remove(entity) ?: return
        framesByAnchor.remove(FrameKey(frame.instance, frame.support, frame.face), entity)
        saveAnchor(frame, player)
        val meta = entity.entityMeta as? ItemFrameMeta
        if (player?.gameMode != GameMode.CREATIVE) {
            val position = entity.position
            Items.spawn(frame.instance, position, ItemStack.of(if (frame.glowing) Material.GLOW_ITEM_FRAME else Material.ITEM_FRAME))
            meta?.item?.takeUnless(ItemStack::isAir)?.let { Items.spawn(frame.instance, position, it) }
        }
        entity.remove()
    }

    private fun onSupportBreak(event: PlayerBlockBreakEvent) {
        if (event.isCancelled) return
        val support = event.blockPosition
        val anchored = frames.entries.filter { (_, frame) -> frame.instance === event.instance && frame.support == support }
        if (anchored.any { (_, frame) -> frame.unreadableItem != null }) {
            event.isCancelled = true
            return
        }
        anchored.forEach { (entity, _) -> removeFrame(entity, event.player) }
    }

    private fun onChunkLoad(event: InstanceChunkLoadEvent) {
        val chunk = event.chunk
        val anchors = anchorsForLoad(chunk)
        val instance = event.instance
        ModuleScheduler.scheduleNextTick {
            if (!chunk.isLoaded || instance.getChunk(chunk.chunkX, chunk.chunkZ) !== chunk) return@scheduleNextTick
            restoreAnchors(chunk, anchors)
        }
    }

    private fun onChunkUnload(event: InstanceChunkUnloadEvent) {
        val instance = event.instance
        val chunkX = event.chunkX
        val chunkZ = event.chunkZ
        // Minestom removes non-player entities with their chunk. Forget their old anchors so a
        // later physical chunk load can restore them.
        frames.entries
            .filter { (_, frame) ->
                frame.instance === instance && frame.support.chunkX() == chunkX && frame.support.chunkZ() == chunkZ
            }.forEach { (entity, frame) ->
                frames.remove(entity, frame)
                framesByAnchor.remove(FrameKey(frame.instance, frame.support, frame.face), entity)
            }
    }

    /** The frame records live in the support block's NBT, so [player]'s change is logged as a PLACE there. */
    private fun saveAnchor(
        frame: Frame,
        player: Player?,
    ) {
        val block = frame.instance.getBlock(frame.support)
        if (block.air()) return
        val anchored =
            frames.entries.filter { (_, value) ->
                value.instance === frame.instance && value.support == frame.support
            }
        if (anchored.isEmpty()) {
            val updated = block.withNbt(block.nbtOrEmpty().remove(FRAME_DATA))
            frame.instance.setBlock(frame.support, updated, false)
            if (player != null) logPlayerBlockChange(player, BlockLogAction.PLACE, frame.instance, frame.support, block, updated)
            updateAnchorIndex(frame.instance, frame.support, present = false)
            return
        }

        val records = ListBinaryTag.builder(BinaryTagTypes.COMPOUND)
        anchored.forEach { (entity, value) ->
            val meta = entity.entityMeta as? ItemFrameMeta ?: return@forEach
            val record =
                CompoundBinaryTag
                    .builder()
                    .putString("face", value.face.name.lowercase())
                    .putBoolean("glowing", value.glowing)
                    .putByte("rotation", meta.rotation.ordinal.toByte())
            val item = value.unreadableItem ?: meta.item.takeUnless(ItemStack::isAir)?.toItemNBT()
            if (item != null) record.put("item", item)
            records.add(record.build())
        }
        val updated = block.withNbt(block.nbtOrEmpty().put(FRAME_DATA, records.build()))
        frame.instance.setBlock(frame.support, updated, false)
        if (player != null) logPlayerBlockChange(player, BlockLogAction.PLACE, frame.instance, frame.support, block, updated)
        updateAnchorIndex(frame.instance, frame.support, present = true)
    }

    private fun anchorsForLoad(chunk: Chunk): Set<BlockVec> {
        chunk.lockReadLock()
        try {
            return indexedAnchors(chunk)
        } finally {
            chunk.unlockReadLock()
        }
    }

    private fun indexedAnchors(chunk: Chunk): Set<BlockVec> =
        ((chunk.getTag(frameAnchorsTag) as? ListBinaryTag) ?: return emptySet())
            .mapNotNull { entry ->
                val record = entry as? CompoundBinaryTag ?: return@mapNotNull null
                val x = record.getInt("x", Int.MIN_VALUE)
                val y = record.getInt("y", Int.MIN_VALUE)
                val z = record.getInt("z", Int.MIN_VALUE)
                if (x == Int.MIN_VALUE || y == Int.MIN_VALUE || z == Int.MIN_VALUE) null else BlockVec(x, y, z)
            }.filterTo(mutableSetOf()) { it.chunkX() == chunk.chunkX && it.chunkZ() == chunk.chunkZ }

    private fun writeAnchors(
        chunk: Chunk,
        anchors: Collection<BlockVec>,
    ) {
        val records = ListBinaryTag.builder(BinaryTagTypes.COMPOUND)
        anchors.forEach { anchor ->
            records.add(
                CompoundBinaryTag
                    .builder()
                    .putInt("x", anchor.blockX())
                    .putInt("y", anchor.blockY())
                    .putInt("z", anchor.blockZ())
                    .build(),
            )
        }
        chunk.setTag(frameAnchorsTag, records.build())
    }

    private fun updateAnchorIndex(
        instance: Instance,
        support: BlockVec,
        present: Boolean,
    ) {
        val chunk = instance.getChunk(support.chunkX(), support.chunkZ()) ?: return
        chunk.lockWriteLock()
        try {
            val anchors = indexedAnchors(chunk).toMutableSet()
            if (present) anchors += support else anchors -= support
            writeAnchors(chunk, anchors)
        } finally {
            chunk.unlockWriteLock()
        }
    }

    private fun restoreAnchors(
        chunk: Chunk,
        anchors: Collection<BlockVec>,
    ) {
        if (!chunk.isLoaded) return
        val instance = chunk.instance
        for (support in anchors) {
            val records = instance.getBlock(support).nbtOrEmpty().getList(FRAME_DATA, BinaryTagTypes.COMPOUND)
            for (entry in records) {
                val record = entry as? CompoundBinaryTag ?: continue
                val face =
                    runCatching { BlockFace.valueOf((record.getString("face", "") ?: "").uppercase()) }.getOrNull() ?: continue
                val key = FrameKey(instance, support, face)
                if (framesByAnchor.containsKey(key)) continue
                val glowing = record.getBoolean("glowing", false)
                val itemNbt = record.getCompound("item").takeUnless { it.isEmpty }
                val item =
                    runCatching { itemNbt?.let { SavedItems.decode(it) } ?: ItemStack.AIR }
                        .onFailure { System.err.println("[ItemFrames] Could not read the item at $support, frame locked: ${it.message}") }
                        .getOrNull()
                val entity = createFrameEntity(glowing, face)
                if (framesByAnchor.putIfAbsent(key, entity) != null) continue
                entity.editEntityMeta(ItemFrameMeta::class.java) { meta ->
                    meta.rotation = Rotation.entries.getOrElse(record.getByte("rotation", 0).toInt()) { Rotation.NONE }
                    meta.item = item ?: ItemStack.AIR
                }
                entity.setInstance(instance, framePosition(support, face))
                frames[entity] = Frame(instance, support, face, glowing, itemNbt.takeIf { item == null })
            }
        }
    }

    private fun consume(
        player: Player,
        hand: PlayerHand,
        stack: ItemStack,
    ) {
        player.setItemInHand(hand, stack.withAmount(stack.amount() - 1))
    }

    private fun createFrameEntity(
        glowing: Boolean,
        face: BlockFace,
    ): Entity =
        object : Entity(if (glowing) EntityType.GLOW_ITEM_FRAME else EntityType.ITEM_FRAME) {
            override fun updateNewViewer(player: Player) {
                super.updateNewViewer(player)
                val item = (entityMeta as? ItemFrameMeta)?.item?.takeUnless(ItemStack::isAir) ?: return
                viewerHook?.invoke(player, item)
            }
        }.also { entity ->
            // AbstractDecorationEntity is static and has no gravity in vanilla.
            entity.setHasPhysics(false)
            entity.setNoGravity(true)
            // Frames never move, so the periodic position sync only costs a viewer lookup per frame.
            // Int.MAX_VALUE, not Long.MAX_VALUE: ticks + Long.MAX_VALUE overflows and syncs every tick.
            entity.synchronizationTicks = Int.MAX_VALUE.toLong()
            entity.editEntityMeta(ItemFrameMeta::class.java) { meta -> meta.direction = face.toDirection() }
        }

    private fun framePosition(
        support: BlockVec,
        face: BlockFace,
    ) = support.add(0.5, 0.5, 0.5).add(face.toDirection().vec().mul(FRAME_OFFSET_FROM_SUPPORT)).asPos()
}
