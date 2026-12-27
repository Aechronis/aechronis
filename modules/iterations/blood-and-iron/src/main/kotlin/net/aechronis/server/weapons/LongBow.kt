package net.aechronis.server.weapons

import net.kyori.adventure.text.format.NamedTextColor

// DURABILITY: undecided, unbreakable for now.
internal val longBow =
    bow(
        name = "longbow",
        label = "Long Bow",
        // From a shooter in light armor, full draws kill light, medium and heavy armor in 4, 6 and 9 hits.
        damage = 7.5F,
        mountable = false,
        lore =
            listOf(
                line("Powerful warbow of yew wood,", NamedTextColor.DARK_AQUA),
                line("requires training and firm footing to master.", NamedTextColor.DARK_AQUA),
                line("[Cannot be used while mounted]", NamedTextColor.GOLD),
                ability("Cannot be used with a shield"),
            ),
    )
