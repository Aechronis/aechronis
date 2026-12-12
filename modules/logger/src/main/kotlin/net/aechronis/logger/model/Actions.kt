package net.aechronis.logger.model

/** Every action enum is stored by its [id]; ids are part of the file format and never change. */
interface StoredEnum {
    val id: Int
}

inline fun <reified E> fromId(id: Int): E where E : Enum<E>, E : StoredEnum =
    enumValues<E>().firstOrNull { it.id == id } ?: error("unknown ${E::class.simpleName} id $id")

enum class BlockAction(
    override val id: Int,
) : StoredEnum {
    BREAK(0),
    PLACE(1),
    WORLDEDIT(2),
    EXPLODE(3),
    REGEN(4),

    /** A door, trapdoor, fence gate, lever or button a player used. Never a rollback target. */
    CLICK(5),
    ;

    /** True when the row is about the block that was there before (a break), not the one left behind. */
    val removes: Boolean get() = this == BREAK || this == EXPLODE
}

enum class ItemAction(
    override val id: Int,
) : StoredEnum {
    DROP(0),
    PICKUP(1),
    CREATIVE_TAKE(2),
    CREATIVE_REMOVE(3),
    DEATH_DROP(4),
}

enum class MessageKind(
    override val id: Int,
) : StoredEnum {
    CHAT(0),
    COMMAND(1),
    CONSOLE(2),
}

enum class SessionAction(
    override val id: Int,
) : StoredEnum {
    JOIN(0),
    QUIT(1),
}

enum class SnapshotAction(
    override val id: Int,
) : StoredEnum {
    DEATH(0),
    LOGOUT(1),
}
