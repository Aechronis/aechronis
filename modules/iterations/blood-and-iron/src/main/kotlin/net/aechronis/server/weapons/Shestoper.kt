package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee

// DURABILITY: undecided, unbreakable for now.
// "Pierces plate armor" has no number yet, so armor applies to it normally.
internal val shestoper =
    Melee(
        name = "shestoper",
        itemName = title("Shestoper"),
        itemModel = model("shestoper"),
        // Ten critical hits kill full heavy armor.
        damage = 5.7,
        attackSpeed = 1 / 1.6,
    )
