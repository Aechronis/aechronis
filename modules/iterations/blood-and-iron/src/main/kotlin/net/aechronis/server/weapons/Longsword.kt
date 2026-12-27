package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee

// DURABILITY: undecided, unbreakable for now.
internal val longsword =
    Melee(
        name = "longsword",
        itemName = title("Longsword"),
        itemLore = listOf(ability("Sweeps nearby enemies")),
        itemModel = model("longsword"),
        damage = 4.7,
        attackSpeed = 1 / 0.625,
        sweepable = true,
    )
