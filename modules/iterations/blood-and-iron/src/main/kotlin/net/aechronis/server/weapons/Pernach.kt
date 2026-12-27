package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee
import net.aechronis.server.constants.Armor
import net.minestom.server.event.entity.EntityDamageEvent

/** A quarter of the full +25% for each of the four heavy pieces. */
private const val BONUS_PER_HEAVY_PIECE = 0.0625F

// DURABILITY: undecided, unbreakable for now.
internal val pernach =
    Melee(
        name = "pernach",
        itemName = title("Pernach"),
        itemLore =
            listOf(
                ability("+50% damage against armor"),
                ability("Up to +25% more against heavy armor, per piece worn"),
            ),
        itemModel = model("pernach"),
        damage = 3.9,
        attackSpeed = 1 / 1.6,
        armoredMultiplier = 1.5,
    )

/** Extra damage for every heavy armor piece the target wears, before armor. */
internal fun onPernachHit(event: EntityDamageEvent) = scalePerPiece(event, pernach) { if (it in Armor.heavy) BONUS_PER_HEAVY_PIECE else 0F }
