package net.aechronis.utils

import net.minestom.server.tag.Tag

object EntityTags {
    val TRANSIENT_ENTITY: Tag<Boolean> = Tag.Boolean("aechronis:transient_entity")

    val DAMAGEABLE_MANNEQUIN: Tag<Boolean> = Tag.Boolean("aechronis:damageable_mannequin")

    /** Set on a player while staff vanish hides them, so modules that can't depend on staff can read it. */
    val VANISHED: Tag<Boolean> = Tag.Boolean("aechronis:vanished")
}
