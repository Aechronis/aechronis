package net.aechronis.server.weapons

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.utils.Mounts
import net.aechronis.horses.managers.Horses
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlotGroup
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.entity.damage.Damage
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.AttributeList
import java.util.WeakHashMap

private const val REACH = 3.0
private const val BRACED_REACH = 6.5
private const val HORSE_DAMAGE_MULTIPLIER = 3.5f
private const val BRACED_PLAYER_DAMAGE_MULTIPLIER = 0.5f
private const val UNHORSED_MILLIS = 15_000L
private const val BRACE_TICKS = 40L

private val bracedReach =
    AttributeList.Modifier(
        Attribute.ENTITY_INTERACTION_RANGE,
        AttributeModifier("aechronis:pike-reach", BRACED_REACH - REACH, AttributeOperation.ADD_VALUE),
        EquipmentSlotGroup.MAIN_HAND,
    )

// Same strength as Slowness III.
private val bracedSlow = AttributeModifier("aechronis:pike-brace", -0.45, AttributeOperation.ADD_MULTIPLIED_TOTAL)

// DURABILITY: undecided, unbreakable for now.
internal val pike =
    Melee(
        name = "pike",
        itemName = title("Pike"),
        itemLore =
            listOf(
                ability("Sneak for 2s to brace: 6.5 block reach"),
                ability("Braced hits deal half damage to players"),
                ability("Braced hits on a horse or its rider dismount"),
                ability("Dismounted riders cannot mount for 15s"),
                ability("Kills a horse in 3 hits"),
                ability("Cannot be used while mounted"),
            ),
        itemModel = model("pike"),
        damage = 3.9,
        attackSpeed = 1 / 0.7,
    )

private fun ItemStack.isPike() = Item.getFromItemStack(this) === pike

private val bracedModel = model("pike-braced")

/** For how many ticks each player has been bracing. */
internal val bracingTicks = WeakHashMap<Player, Long>()

/** The lance's charge bar, filling while the pike is being braced. */
private fun braceMeter(progress: Float): Component {
    val bar = Component.text()
    repeat(METER_SEGMENTS) {
        val full = TextColor.lerp(it / (METER_SEGMENTS - 1F), METER_START, METER_END)
        val fill = (progress * METER_SEGMENTS - it).coerceIn(0F, 1F)
        bar.append(Component.text("■", TextColor.lerp(fill, METER_EMPTY, full)))
    }
    val braced = progress >= 1F
    val label = if (braced) "▶ Braced" else "▶ Bracing"
    return bar.append(Component.text(label, if (braced) METER_END else NamedTextColor.GRAY)).build()
}

/** Sneaking with the pike for [BRACE_TICKS] braces it. Runs every player tick. */
internal fun bracePike(player: Player) {
    val held = player.itemInMainHand
    val holding = held.isPike()
    val bracing = holding && player.isSneaking && !Mounts.isMounted(player)
    val ticks = if (bracing) bracingTicks.merge(player, 1L, Long::plus) ?: 0L else 0L
    val braced = ticks > BRACE_TICKS

    // Slowed from the start, as the pike is being set.
    toggleSpeedModifier(player, bracedSlow, bracing)
    if (bracing) {
        if (player.aliveTicks % METER_TICKS == 0L) player.sendActionBar(braceMeter(ticks.toFloat() / BRACE_TICKS))
    } else if (bracingTicks.remove(player) != null) {
        player.sendActionBar(Component.empty())
    }

    // The client has no "holder is sneaking" model property, so swap the held pike's model server side.
    // ponytail: only the held pike is updated; one switched away while braced stays braced until held again.
    if (!holding) return
    val wanted = if (braced) bracedModel else pike.itemModel
    if (held.get(DataComponents.ITEM_MODEL) == wanted) return
    val modifiers = held.get(DataComponents.ATTRIBUTE_MODIFIERS)?.modifiers.orEmpty() - bracedReach
    player.itemInMainHand =
        held
            .withItemModel(wanted)
            .with(DataComponents.ATTRIBUTE_MODIFIERS, AttributeList(if (braced) modifiers + bracedReach else modifiers))
}

/** A braced hit trades damage to players for its long reach, and unhorses a rider whether it lands on them or their horse. */
internal fun onPikeHit(event: EntityDamageEvent) {
    val damage = event.damage
    if (damage.type != DamageType.PLAYER_ATTACK) return
    val attacker = damage.attacker as? Player ?: return
    val held = attacker.itemInMainHand
    if (!held.isPike()) return

    if (Mounts.isMounted(attacker)) {
        Mounts.showBlocked(attacker)
        event.isCancelled = true
        return
    }

    val target = event.entity
    val horse = target.entityType == EntityType.HORSE
    if (horse) damage.amount *= HORSE_DAMAGE_MULTIPLIER

    // The model changes together with the reach, so every long range hit counts as braced.
    if (held.get(DataComponents.ITEM_MODEL) != bracedModel) return
    // A pike put away while braced keeps that model and reach until the next tick: that is not a brace.
    if (attacker !in bracingTicks) {
        event.isCancelled = true
        return
    }

    if (horse) {
        // A harmless hit on the rider brings them back here, unless they are protected (ally, safe zone, respawn).
        // Without a combat kind, as a shield does not cover the horse.
        target.passengers.filterIsInstance<Player>().forEach { rider ->
            Combat.applyDamageWithoutImmunity(rider, Damage(DamageType.PLAYER_ATTACK, attacker, attacker, null, 0f))
        }
        return
    }

    if (target is Player) damage.amount *= BRACED_PLAYER_DAMAGE_MULTIPLIER

    val rider = (target as? Player)?.takeIf(Mounts::isMounted) ?: return
    // Next tick, so a hit another listener cancels (protected land, respawn) does not dismount.
    rider.scheduler().scheduleNextTick {
        if (event.isCancelled) return@scheduleNextTick
        Horses.dismount(rider)
        Horses.blockMounting(rider, UNHORSED_MILLIS)
    }
}
