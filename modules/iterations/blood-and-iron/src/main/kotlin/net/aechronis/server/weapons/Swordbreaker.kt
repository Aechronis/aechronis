package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee

// DURABILITY: undecided, unbreakable for now.
internal val swordbreaker =
    Melee(
        name = "swordbreaker",
        itemName = title("Swordbreaker"),
        itemLore =
            listOf(
                ability("3 hits in a row: Speed I for 5s"),
                ability("In off hand: +0.8 main hand damage"),
            ),
        itemModel = model("swordbreaker"),
        damage = 2.9,
        attackSpeed = 1 / 0.78,
        offHandBonus = 0.8,
    )
