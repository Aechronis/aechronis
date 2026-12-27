package net.aechronis.server.weapons

import net.kyori.adventure.text.format.NamedTextColor

// DURABILITY: undecided, unbreakable for now.
internal val shortBow =
    bow(
        name = "shortbow",
        label = "Mongol Short Bow",
        // From a shooter in light armor, full draws kill light, medium and heavy armor in 9, 9 and 13 hits.
        damage = 3.7F,
        mediumMultiplier = 1.4F,
        heavyMultiplier = 1.5F,
        mountable = true,
        lore =
            listOf(
                line("Compact hunting bow,", NamedTextColor.DARK_AQUA),
                line("favored by mounted archers.", NamedTextColor.DARK_AQUA),
                line("[Can be used while mounted]", NamedTextColor.GOLD),
                ability("+40% damage against full medium armor"),
                ability("+50% damage against full heavy armor"),
            ),
    )
