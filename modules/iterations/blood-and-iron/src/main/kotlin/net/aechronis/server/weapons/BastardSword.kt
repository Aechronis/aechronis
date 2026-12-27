package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee

// DURABILITY: undecided, unbreakable for now.
internal val bastardSword =
    Melee(
        name = "bastard-sword",
        itemName = title("Bastard Sword"),
        itemLore = listOf(ability("3 hits in a row: Speed I for 5s")),
        itemModel = model("bastard-sword"),
        damage = 5.1,
        attackSpeed = 1 / 0.625,
    )
