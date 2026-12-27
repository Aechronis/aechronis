package net.aechronis.vanilla.managers

import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.vanilla.Vanilla
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.instance.block.Block
import net.minestom.server.item.Material
import net.minestom.server.potion.PotionEffect
import net.minestom.server.registry.RegistryKey
import net.minestom.server.timer.TaskSchedule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object EnvironmentalDamage {
    private val fireContactTicks = ConcurrentHashMap<UUID, Int>()
    private val voidDamageTicks = ConcurrentHashMap<UUID, Int>()
    private val IN_FIRE: RegistryKey<DamageType> = DamageType.IN_FIRE
    private val ON_FIRE: RegistryKey<DamageType> = DamageType.ON_FIRE
    private val DROWN: RegistryKey<DamageType> = DamageType.DROWN
    private const val MAX_FREEZE_TICKS = 140
    private val LEATHER_ARMOR =
        setOf(Material.LEATHER_HELMET, Material.LEATHER_CHESTPLATE, Material.LEATHER_LEGGINGS, Material.LEATHER_BOOTS)

    fun init() {
        ModuleScheduler
            .buildTask(::tick)
            .repeat(TaskSchedule.tick(1))
            .schedule()
        Vanilla.eventNode.addListener(PlayerDeathEvent::class.java, ::removePlayer)
        Vanilla.eventNode.addListener(PlayerDisconnectEvent::class.java, ::removePlayer)
    }

    private fun tick() {
        for (player in MinecraftServer.getConnectionManager().onlinePlayers) {
            tickPlayer(player)
        }
    }

    internal fun tickPlayer(player: Player) {
        if (player.gameMode == GameMode.CREATIVE || player.gameMode == GameMode.SPECTATOR) {
            reset(player)
            return
        }
        if (Vanilla.config.fireDamageEnabled) tickFire(player) else fireContactTicks.remove(player.uuid)
        if (Vanilla.config.drowningEnabled) tickDrowning(player)
        if (Vanilla.config.voidDamageEnabled) tickVoid(player) else voidDamageTicks.remove(player.uuid)
        tickFreeze(player)
    }

    /**
     * The client only builds up freeze locally and never decays it; vanilla's server decays it and syncs the
     * value. Without this a player stays frozen forever after leaving powder snow.
     */
    private fun tickFreeze(player: Player) {
        val metadata = player.entityMeta
        val frozen = metadata.tickFrozen
        if (blocksOccupiedBy(player).any { it === Block.POWDER_SNOW } && !isFreezeImmune(player)) {
            metadata.tickFrozen = minOf(MAX_FREEZE_TICKS, frozen + 1)
        } else if (frozen > 0) {
            metadata.tickFrozen = maxOf(0, frozen - 2)
        }
    }

    private fun isFreezeImmune(player: Player): Boolean = EquipmentSlot.armors().any { player.getEquipment(it).material() in LEATHER_ARMOR }

    private fun tickVoid(player: Player) {
        if (player.position.y >= Vanilla.config.voidDamageY) {
            voidDamageTicks.remove(player.uuid)
            return
        }

        val ticks = (voidDamageTicks[player.uuid] ?: (Vanilla.config.voidDamageTicks - 1)) + 1
        if (ticks >= Vanilla.config.voidDamageTicks) {
            player.damage(DamageType.OUT_OF_WORLD, Vanilla.config.voidDmg)
            voidDamageTicks[player.uuid] = 0
        } else {
            voidDamageTicks[player.uuid] = ticks
        }
    }

    private fun tickFire(player: Player) {
        if (isInWaterOrBubbleColumn(player)) {
            player.fireTicks = 0
            fireContactTicks.remove(player.uuid)
            return
        }

        if (isInFire(player)) {
            player.fireTicks = maxOf(player.fireTicks, Vanilla.config.fireTicks)
            if (player.hasEffect(PotionEffect.FIRE_RESISTANCE)) {
                fireContactTicks.remove(player.uuid)
                return
            }
            val ticks = (fireContactTicks[player.uuid] ?: (Vanilla.config.fireContactTicks - 1)) + 1
            if (ticks >= Vanilla.config.fireContactTicks) {
                player.damage(IN_FIRE, Vanilla.config.fireDmg)
                fireContactTicks[player.uuid] = 0
            } else {
                fireContactTicks[player.uuid] = ticks
            }
            return
        }

        fireContactTicks.remove(player.uuid)
        if (player.fireTicks > 0 && player.fireTicks % 20 == 0 && !player.hasEffect(PotionEffect.FIRE_RESISTANCE)) {
            player.damage(ON_FIRE, Vanilla.config.fireDmg)
        }
    }

    private fun tickDrowning(player: Player) {
        val metadata = player.entityMeta
        if (!isEyeInWater(player) || canBreatheUnderwater(player)) {
            metadata.airTicks = Vanilla.config.maxAirTicks
            return
        }

        val airTicks = metadata.airTicks - 1
        if (airTicks == -20) {
            metadata.airTicks = 0
            player.damage(DROWN, Vanilla.config.drowningDmg)
        } else {
            metadata.airTicks = airTicks
        }
    }

    private fun isInFire(player: Player): Boolean = blocksOccupiedBy(player).any { it === Block.FIRE || it === Block.SOUL_FIRE }

    private fun isInWaterOrBubbleColumn(player: Player): Boolean =
        blocksOccupiedBy(player).any { it === Block.WATER || it === Block.BUBBLE_COLUMN }

    private fun isEyeInWater(player: Player): Boolean {
        val instance = player.instance ?: return false
        val eye = player.position.add(0.0, player.eyeHeight, 0.0)
        return instance.getBlock(eye, Block.Getter.Condition.TYPE) === Block.WATER
    }

    private fun canBreatheUnderwater(player: Player): Boolean =
        player.hasEffect(PotionEffect.WATER_BREATHING) || player.hasEffect(PotionEffect.CONDUIT_POWER)

    private fun blocksOccupiedBy(player: Player): Sequence<Block> =
        sequence {
            val instance = player.instance ?: return@sequence
            val blocks = player.boundingBox.getBlocks(player.position)
            while (blocks.hasNext()) {
                val block = blocks.next()
                // At a chunk border the player can reach into a chunk that is not loaded, where getBlock throws.
                if (!instance.isChunkLoaded(block.blockX() shr 4, block.blockZ() shr 4)) continue
                yield(instance.getBlock(block.blockX(), block.blockY(), block.blockZ(), Block.Getter.Condition.TYPE) ?: Block.AIR)
            }
        }

    private fun removePlayer(event: PlayerDeathEvent) = reset(event.player)

    private fun removePlayer(event: PlayerDisconnectEvent) = reset(event.player)

    private fun reset(player: Player) {
        fireContactTicks.remove(player.uuid)
        voidDamageTicks.remove(player.uuid)
        player.fireTicks = 0
        player.entityMeta.airTicks = Vanilla.config.maxAirTicks
        player.entityMeta.tickFrozen = 0
    }
}
