package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee
import net.aechronis.server.constants.Armor
import net.minestom.server.event.entity.EntityDamageEvent

// A quarter of the full set's -5%.
private const val PENALTY_PER_HEAVY_PIECE = -0.0125F

// DURABILITY: undecided, unbreakable for now.
internal val handAxe =
    Melee(
        name = "handaxe",
        itemName = title("Hand Axe"),
        itemLore =
            listOf(
                ability("Breaks a raised shield in one hit"),
                ability("Cannot be used with a shield"),
                ability("-5% damage against full heavy armor"),
            ),
        itemModel = model("handaxe"),
        // Charged hits kill every armor set in one to three hits less than the longsword.
        damage = 5.6,
        attackSpeed = 1 / 0.625,
    )

/** Slightly less damage for every heavy armor piece the target wears, before armor. */
internal fun onHandAxeHit(event: EntityDamageEvent) =
    scalePerPiece(event, handAxe) { if (it in Armor.heavy) PENALTY_PER_HEAVY_PIECE else 0F }
