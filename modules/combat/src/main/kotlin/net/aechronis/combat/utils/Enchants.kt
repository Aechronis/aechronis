package net.aechronis.combat.utils

import net.aechronis.combat.Combat
import net.aechronis.combat.CombatConfig
import net.aechronis.combat.EnchantConfig
import net.aechronis.combat.listeners.BurnListener
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.objects.Throwable
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.Damage
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.EnchantmentList
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.registry.RegistryKey
import net.minestom.server.registry.RegistryTag
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.min
import kotlin.math.roundToInt

fun interface MeleeEnchantHook {
    fun onHit(
        attacker: Player,
        target: LivingEntity,
        level: Int,
        damage: Float,
    )
}

/**
 * Combat effects of the enchantments on an item stack. Minestom runs none itself. Strengths come
 * from [CombatConfig.enchants].
 */
object Enchants {
    private val hooks = HashMap<RegistryKey<Enchantment>, MeleeEnchantHook>()
    private val config get() = Combat.config.enchants

    private val meleeEnchants =
        setOf(Enchantment.SHARPNESS, Enchantment.KNOCKBACK, Enchantment.FIRE_ASPECT, Enchantment.SWEEPING_EDGE)
    private val armorEnchants =
        setOf(
            Enchantment.PROTECTION,
            Enchantment.FIRE_PROTECTION,
            Enchantment.BLAST_PROTECTION,
            Enchantment.PROJECTILE_PROTECTION,
            Enchantment.THORNS,
            Enchantment.FEATHER_FALLING,
        )

    private val fireDamage =
        setOf(DamageType.IN_FIRE, DamageType.ON_FIRE, DamageType.LAVA, DamageType.CAMPFIRE, DamageType.HOT_FLOOR)

    /** Handled by the vanilla module on whatever tool is held. */
    private val toolEnchants = setOf(Enchantment.EFFICIENCY, Enchantment.SILK_TOUCH, Enchantment.UNBREAKING)

    /** Why [enchantment] would do nothing on [item], or null when it has an effect. */
    internal fun inertReason(
        enchantment: RegistryKey<Enchantment>,
        item: ItemStack,
    ): String? = inertReason(enchantment, Item.getFromItemStack(item), item.has(DataComponents.EQUIPPABLE))

    internal fun inertReason(
        enchantment: RegistryKey<Enchantment>,
        item: Item?,
        wearable: Boolean = item is ArmorPiece,
    ): String? {
        val melee = item as? Melee
        return when {
            enchantment in toolEnchants -> null
            enchantment in armorEnchants ->
                if (wearable) null else "it only works on worn armor"
            enchantment == Enchantment.POWER ->
                if (item is Throwable && item.vanillaArrow) null else "it only works on combat bows"
            enchantment !in meleeEnchants && enchantment !in hooks -> "it has no effect on this server"
            melee == null -> "it only works on combat melee weapons"
            enchantment == Enchantment.SWEEPING_EDGE && !melee.sweepable -> "this weapon cannot sweep"
            else -> null
        }
    }

    /**
     * Adds a custom enchantment. Call before registering the items that use it.
     * The returned key works like a vanilla one in item definitions and `/combatadmin enchant`.
     */
    fun register(
        id: Key,
        name: Component,
        onMeleeHit: MeleeEnchantHook,
    ): RegistryKey<Enchantment> {
        val registry = MinecraftServer.getEnchantmentRegistry()
        // the registry outlives a module reload
        val key =
            registry.getKey(id) ?: registry.register(
                id,
                Enchantment
                    .builder()
                    .description(name)
                    .supportedItems(RegistryTag.direct(Material.ECHO_SHARD))
                    .maxLevel(255)
                    .build(),
            )
        hooks[key] = onMeleeHit
        return key
    }

    internal fun clearHooks() = hooks.clear()

    fun level(
        item: ItemStack,
        enchantment: RegistryKey<Enchantment>,
    ): Int = item.get(DataComponents.ENCHANTMENTS, EnchantmentList.EMPTY).level(enchantment)

    internal fun sharpnessBonus(
        level: Int,
        config: EnchantConfig = this.config,
    ): Double = if (level <= 0) 0.0 else config.sharpnessPerLevel * level + config.sharpnessBase

    /** What Sharpness multiplies the weapon's own damage by, before [sharpnessBonus]. */
    internal fun sharpnessMultiplier(
        level: Int,
        config: EnchantConfig = this.config,
    ): Double = 1.0 + config.sharpnessSharePerLevel * level

    /** What Power multiplies an arrow's damage by. */
    internal fun powerMultiplier(
        level: Int,
        config: EnchantConfig = this.config,
    ): Float = if (level <= 0) 1F else (1.0 + config.powerPerLevel * level + config.powerBase).toFloat()

    /** Sweeping attack damage before cooldown: 1, plus Sweeping Edge's share of the weapon damage. */
    internal fun sweepDamage(
        weaponDamage: Double,
        level: Int,
    ): Double = 1.0 + weaponDamage * level / (level + 1.0)

    /** Damage multiplier left after [points] protection points. */
    internal fun protectionMultiplier(
        points: Int,
        config: EnchantConfig = this.config,
    ): Float = (1.0 - min(points, config.protectionMaxPoints) * config.protectionPerPoint).coerceIn(0.0, 1.0).toFloat()

    internal fun protectionFactor(
        player: Player,
        damage: Damage,
    ): Float {
        val type = damage.type
        // fall damage already reads the armor's enchantments where it is dealt
        if (type == DamageType.FALL || type == DamageType.OUT_OF_WORLD || type == DamageType.GENERIC_KILL) return 1f

        val kind = damage.combatDamageKind()
        val special =
            when {
                kind == CombatDamageKind.PROJECTILE -> Enchantment.PROJECTILE_PROTECTION
                kind == CombatDamageKind.EXPLOSION || type == DamageType.EXPLOSION || type == DamageType.PLAYER_EXPLOSION ->
                    Enchantment.BLAST_PROTECTION
                type in fireDamage -> Enchantment.FIRE_PROTECTION
                else -> null
            }
        val general = type != DamageType.STARVE && type != DamageType.DROWN

        var points = 0
        for (slot in EquipmentSlot.armors()) {
            val item = player.getEquipment(slot)
            if (general) points += level(item, Enchantment.PROTECTION) * config.protectionPointsPerLevel
            if (special != null) points += level(item, special) * config.specialProtectionPointsPerLevel
        }
        return protectionMultiplier(points)
    }

    /** Effects of a melee hit that landed. [weapon] is the stack that was swung. */
    internal fun onMeleeHit(
        attacker: Player,
        target: LivingEntity,
        weapon: ItemStack,
        damage: Float,
    ) {
        if (target.isDead) return
        ignite(attacker, target, weapon)
        for ((enchantment, hook) in hooks) {
            val level = level(weapon, enchantment)
            if (level > 0) hook.onHit(attacker, target, level, damage)
        }
    }

    private fun ignite(
        attacker: Player,
        target: LivingEntity,
        weapon: ItemStack,
    ) {
        val level = level(weapon, Enchantment.FIRE_ASPECT)
        if (level <= 0) return
        // like vanilla, every worn piece shortens the burn
        val fireProtection = EquipmentSlot.armors().sumOf { level(target.getEquipment(it), Enchantment.FIRE_PROTECTION) }
        val reduction = fireProtection * config.fireProtectionBurnReductionPerLevel
        val ticks = (level * config.fireAspectTicksPerLevel * (1.0 - reduction).coerceAtLeast(0.0)).roundToInt()
        if (ticks <= 0) return

        BurnListener.ignite(target, ticks, attacker, weapon.get(DataComponents.CUSTOM_NAME))
    }

    /** The victim's armor may hurt a melee attacker back. */
    internal fun thorns(
        attacker: Player,
        victim: LivingEntity,
    ) {
        if (attacker.isDead) return
        val random = ThreadLocalRandom.current()
        // every piece gets its own roll, but one hit is only answered once
        val triggered =
            EquipmentSlot.armors().any {
                random.nextDouble() < level(victim.getEquipment(it), Enchantment.THORNS) * config.thornsChancePerLevel
            }
        if (!triggered) return

        val amount = config.thornsMinDamage + random.nextFloat() * (config.thornsMaxDamage - config.thornsMinDamage)
        Combat.applyDamageWithoutImmunity(
            attacker,
            Damage(DamageType.THORNS, victim, victim, null, amount).withCombatAttribution(CombatDamageKind.MELEE),
        )
    }
}
