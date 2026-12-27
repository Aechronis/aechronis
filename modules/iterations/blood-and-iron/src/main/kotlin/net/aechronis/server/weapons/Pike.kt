package net.aechronis.server.weapons

import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.utils.Mounts
import net.aechronis.horses.managers.Horses
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlotGroup
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.AttributeList

private const val REACH = 3.0
private const val BRACED_REACH = 6.5
private const val HORSE_DAMAGE_MULTIPLIER = 1.5f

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
                ability("Sneak to brace: 6.5 block reach against cavalry"),
                ability("Braced hits dismount riders"),
                ability("+50% damage to horses"),
                ability("Cannot be used while mounted"),
            ),
        itemModel = model("pike"),
        damage = 3.9,
        attackSpeed = 1 / 0.7,
    )

private fun ItemStack.isPike() = Item.getFromItemStack(this) === pike

/** Sneaking with the pike braces it. Runs every player tick. */
internal fun bracePike(player: Player) {
    val held = player.itemInMainHand
    val holding = held.isPike()
    val braced = holding && player.isSneaking && !Mounts.isMounted(player)

    toggleSpeedModifier(player, bracedSlow, braced)

    // The client has no "holder is sneaking" model property, so swap the held pike's model server side.
    // ponytail: only the held pike is updated; one switched away while braced stays braced until held again.
    if (!holding) return
    val wanted = model(if (braced) "pike-braced" else "pike")
    if (held.get(DataComponents.ITEM_MODEL) == wanted) return
    val modifiers = held.get(DataComponents.ATTRIBUTE_MODIFIERS)?.modifiers.orEmpty() - bracedReach
    player.itemInMainHand =
        held
            .withItemModel(wanted)
            .with(DataComponents.ATTRIBUTE_MODIFIERS, AttributeList(if (braced) modifiers + bracedReach else modifiers))
}

/** The long reach is only for cavalry, extra damage is only for horses, and a braced hit unhorses a rider. */
internal fun onPikeHit(event: EntityDamageEvent) {
    val damage = event.damage
    if (damage.type != DamageType.PLAYER_ATTACK) return
    val attacker = damage.attacker as? Player ?: return
    if (!attacker.itemInMainHand.isPike()) return

    if (Mounts.isMounted(attacker)) {
        Mounts.showBlocked(attacker)
        event.isCancelled = true
        return
    }

    val target = event.entity
    val horse = target.entityType == EntityType.HORSE
    val rider = (target as? Player)?.takeIf(Mounts::isMounted)
    // Unbraced, the client already keeps to the normal reach and Minestom checks it with some room for lag.
    val longReach = attacker.getAttributeValue(Attribute.ENTITY_INTERACTION_RANGE) > REACH
    if (longReach && !horse && rider == null && distanceSquared(attacker, target) > REACH * REACH) {
        event.isCancelled = true
        return
    }

    if (horse) damage.amount *= HORSE_DAMAGE_MULTIPLIER

    if (rider != null && attacker.isSneaking) {
        // Next tick, so a hit another listener cancels (protected land, respawn) does not dismount.
        rider.scheduler().scheduleNextTick { if (!event.isCancelled) Horses.dismount(rider) }
    }
}

/** Eye to the nearest point of the target's hitbox, as Minestom measures interaction range. */
private fun distanceSquared(
    player: Player,
    target: Entity,
): Double {
    val eye = player.position.add(0.0, player.eyeHeight, 0.0)
    val position = target.position
    val half = target.boundingBox.width() / 2.0
    val x = eye.x() - eye.x().coerceIn(position.x() - half, position.x() + half)
    val y = eye.y() - eye.y().coerceIn(position.y(), position.y() + target.boundingBox.height())
    val z = eye.z() - eye.z().coerceIn(position.z() - half, position.z() + half)
    return x * x + y * y + z * z
}
