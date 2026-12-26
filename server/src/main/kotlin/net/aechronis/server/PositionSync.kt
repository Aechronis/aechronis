package net.aechronis.server

import net.minestom.server.ServerFlag
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.Player
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.event.instance.AddEntityToInstanceEvent

/**
 * Minestom resends every entity's position each second, and each resend looks through every chunk in view for
 * players. Most entities are parked vehicle parts and displays that send any move themselves, so for them it can run
 * less often. Players keep the default: when the anticheat corrects one, the resend is what fixes them for viewers.
 */
internal object PositionSync {
    private const val SYNC_TICKS = 100L

    // Entity.SYNCHRONIZE_ONLY_ENTITIES: these move without sending it, so the resend is their only position update.
    private val syncOnlyTypes =
        setOf(
            EntityType.ITEM,
            EntityType.FALLING_BLOCK,
            EntityType.ARROW,
            EntityType.SPECTRAL_ARROW,
            EntityType.TRIDENT,
            EntityType.LLAMA_SPIT,
            EntityType.WIND_CHARGE,
            EntityType.FISHING_BOBBER,
            EntityType.SNOWBALL,
            EntityType.EGG,
            EntityType.ENDER_PEARL,
            EntityType.SPLASH_POTION,
            EntityType.LINGERING_POTION,
            EntityType.EYE_OF_ENDER,
            EntityType.DRAGON_FIREBALL,
            EntityType.FIREBALL,
            EntityType.SMALL_FIREBALL,
            EntityType.TNT,
        )

    fun install(node: EventNode<Event>) {
        node.addListener(AddEntityToInstanceEvent::class.java) { event ->
            val entity = event.entity
            // Leave entities alone that picked their own interval.
            if (entity.synchronizationTicks != ServerFlag.ENTITY_SYNCHRONIZATION_TICKS.toLong()) return@addListener
            if (entity !is Player && entity.entityType !in syncOnlyTypes) entity.synchronizationTicks = SYNC_TICKS
        }
    }
}
