package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee
import net.aechronis.server.constants.Armor
import net.minestom.server.event.entity.EntityDamageEvent

// Full sets add 10% and 30%, a quarter of it per piece.
private const val BONUS_PER_LIGHT_PIECE = 0.025F
private const val BONUS_PER_STEEL_PIECE = 0.075F

// DURABILITY: undecided, unbreakable for now.

/** Melee only; the thrown weapon is [javelin]. */
internal val spear =
    Melee(
        name = "iron-spear",
        itemName = title("Spear"),
        itemLore =
            listOf(
                ability("4.5 block reach"),
                ability("Up to +10% damage against light armor, +30% against medium and heavy, per piece worn"),
            ),
        itemModel = model("spear"),
        // With the armor bonuses and the weaker critical, every kill takes two or three more hits than the longsword's.
        damage = 3.4,
        attackSpeed = 1 / 0.625,
        reach = 4.5,
        criticalMultiplier = 1.35,
    )

/** Extra damage for every armor piece the target wears, before armor. */
internal fun onSpearHit(event: EntityDamageEvent) =
    scalePerPiece(event, spear) { if (it in Armor.light) BONUS_PER_LIGHT_PIECE else BONUS_PER_STEEL_PIECE }
