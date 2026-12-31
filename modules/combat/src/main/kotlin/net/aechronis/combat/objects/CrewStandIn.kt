package net.aechronis.combat.objects

import net.aechronis.combat.storage.HatCollection
import net.minestom.server.collision.BoundingBox
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.metadata.avatar.MannequinMeta
import net.minestom.server.instance.Instance
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.network.packet.server.play.EntityEquipmentPacket
import net.minestom.server.network.player.ResolvableProfile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The standing figure shown in place of a seated, invisible crew member. Observers see [body]
 * at the crew position. The crew member's own camera is at that body's eyes, where a player
 * model would fill the view from inside its head, so they see a private copy kept behind
 * their camera instead: out of sight in first person, standing in front of the F5 camera.
 *
 * While spawned, [owner]'s own hitbox is empty and [body] takes hits on their behalf, so they
 * stay hittable where others see them even while their camera is at a weapon sight. The private
 * copy is not a LivingEntity, so nothing can hit it.
 */
internal class CrewStandIn(
    val owner: Player,
) {
    private class Body(
        owner: Player,
    ) : LivingEntity(EntityType.MANNEQUIN) {
        init {
            dress(this, owner)
            armor(owner).forEach { (slot, item) -> setEquipment(slot, item) }
            // Damage passes to the owner; the figure itself must stay at the crew station.
            getAttribute(Attribute.KNOCKBACK_RESISTANCE).baseValue = 1.0
        }
    }

    private class SelfView(
        owner: Player,
    ) : Entity(EntityType.MANNEQUIN) {
        private var equipment = armor(owner)

        init {
            dress(this, owner)
        }

        override fun updateNewViewer(player: Player) {
            super.updateNewViewer(player)
            player.sendPacket(EntityEquipmentPacket(entityId, equipment))
        }

        fun hold(item: ItemStack) {
            equipment = equipment + (EquipmentSlot.MAIN_HAND to item)
            sendPacketToViewers(EntityEquipmentPacket(entityId, equipment))
        }
    }

    val body: LivingEntity = Body(owner)
    private val selfView = SelfView(owner)
    private var heaving: Boolean? = null
    private var heaveTicks = 0
    private var lastYaw = 0f
    private var restTicks = 0
    private var restsBehindView = false
    private var restingYaw = 0f
    private val ownerBounds = owner.boundingBox

    fun isBody(entity: Entity): Boolean = entity === body

    fun spawn(
        instance: Instance,
        position: Pos,
    ) {
        body.updateViewableRule { it !== owner }
        selfView.isAutoViewable = false
        selfView.updateViewableRule { it === owner }
        body.setInstance(instance, position)
        selfView.setInstance(instance, selfViewPosition(position))
        selfView.addViewer(owner)
        owner.boundingBox = BoundingBox(0.0, 0.0, 0.0)
    }

    /**
     * [position] is the crew position, carrying the crew member's view; [eye] is their camera when it is elsewhere.
     * With a [facing], the figure looks that way, as raised arms point where the head does, and the private copy stands
     * still behind it instead of swinging round after every turn of the view.
     */
    fun follow(
        position: Pos,
        eye: Point? = null,
        facing: Pos? = null,
    ) {
        move(body, if (facing == null) position else position.withView(facing))
        // Raised arms reach over a camera lower than the figure's own eyes, so the figure steps back from it.
        val drop = if (eye == null) 0.0 else position.y + owner.eyeHeight - eye.y()
        val offset = if (heaving == null) SELF_VIEW_OFFSET else RAISED_ARMS_OFFSET
        val yaw = if (facing == null) position.yaw else restingYaw(position, facing.yaw) ?: return
        val view = position.withView(yaw, facing?.pitch ?: position.pitch)
        move(selfView, selfViewPosition(view, offset + drop.coerceIn(0.0, MAX_STEP_BACK)))
        if (owner !in selfView.viewers) selfView.addViewer(owner)
    }

    /**
     * Where the private copy can stand without the crew member seeing it over their shoulder: behind [facing], or behind
     * their [view] when they are looking elsewhere, unless they look down at its feet. A client shows the copy moving a
     * few ticks late, so it is taken away as the view nears it and comes back once the view rests. Null while it is away.
     */
    private fun restingYaw(
        view: Pos,
        facing: Float,
    ): Float? {
        restTicks = if (turn(lastYaw, view.yaw) > RESTING_TURN) 0 else restTicks + 1
        lastYaw = view.yaw
        val looksDown = view.pitch > CLEAR_PITCH
        val resting = if (restsBehindView) restingYaw else facing
        if (owner in selfView.viewers) {
            if (!looksDown && turn(resting, view.yaw) <= CLEAR_TURN) return resting
            selfView.removeViewer(owner)
        }
        if (looksDown || restTicks < REST_TICKS) return null
        restsBehindView = turn(facing, view.yaw) > CLEAR_TURN
        restingYaw = view.yaw
        return if (restsBehindView) view.yaw else facing
    }

    private fun turn(
        from: Float,
        to: Float,
    ): Float = abs((to - from).mod(360f).let { if (it > 180f) it - 360f else it })

    /**
     * Call every tick to hold the arms out in front, or to pull with them again and again while [heaving].
     * These are the poses of a loaded and of a loading crossbow; the crossbow itself is invisible.
     */
    fun raiseArms(heaving: Boolean) {
        if (this.heaving != heaving) {
            this.heaving = heaving
            heaveTicks = 0
            val item = if (heaving) UNLOADED_CROSSBOW else LOADED_CROSSBOW
            body.setEquipment(EquipmentSlot.MAIN_HAND, item)
            selfView.hold(item)
            if (!heaving) setPulling(false)
        }
        if (heaving && heaveTicks++ % HEAVE_TICKS == 0) {
            // Letting go first restarts the pull.
            setPulling(false)
            setPulling(true)
        }
    }

    private fun setPulling(pulling: Boolean) {
        for (figure in listOf(body, selfView)) {
            figure.editEntityMeta(MannequinMeta::class.java) { it.isHandActive = pulling }
        }
    }

    fun remove() {
        try {
            if (!body.isRemoved) body.remove()
            if (!selfView.isRemoved) selfView.remove()
        } finally {
            owner.boundingBox = ownerBounds
        }
    }

    private fun move(
        figure: Entity,
        position: Pos,
    ) {
        if (figure.position != position) figure.teleport(position)
    }

    // A level head reaches about 0.28 blocks around the eye. The extra margin keeps it clear
    // of the camera while the client interpolates the copy through ordinary turns.
    private fun selfViewPosition(
        position: Pos,
        offset: Double = SELF_VIEW_OFFSET,
    ): Pos {
        val yaw = Math.toRadians(position.yaw.toDouble())
        return Pos(
            position.x + sin(yaw) * offset,
            position.y,
            position.z - cos(yaw) * offset,
            position.yaw,
            0f,
        )
    }

    private companion object {
        const val SELF_VIEW_OFFSET = 0.5
        const val RAISED_ARMS_OFFSET = 1.0
        const val MAX_STEP_BACK = 0.6

        // Degrees the view can turn away from a figure at its back, on a wide field of view, before seeing its hands.
        const val CLEAR_TURN = 45f
        const val CLEAR_PITCH = 45f
        const val RESTING_TURN = 2f
        const val REST_TICKS = 5

        // A crossbow takes 25 ticks to load.
        const val HEAVE_TICKS = 28
        val UNLOADED_CROSSBOW: ItemStack = ItemStack.of(Material.CROSSBOW).withItemModel("aechronis:invisible")
        val LOADED_CROSSBOW: ItemStack =
            UNLOADED_CROSSBOW.with(DataComponents.CHARGED_PROJECTILES, listOf(ItemStack.of(Material.ARROW)))

        fun dress(
            figure: Entity,
            owner: Player,
        ) {
            figure.setNoGravity(true)
            figure.setHasPhysics(false)
            figure.editEntityMeta(MannequinMeta::class.java) { meta ->
                // Players without skin textures (offline logins) keep the default skin derived from their UUID.
                val skin = owner.skin
                val defaultSkin = ResolvableProfile.Partial(null, owner.uuid, emptyList())
                meta.profile = if (skin != null) ResolvableProfile(skin) else ResolvableProfile(defaultSkin)
                // Hide the default "NPC" label under the figure.
                meta.description = null
                meta.isImmovable = true
                meta.displayedSkinParts = owner.settings.displayedSkinParts
                meta.mainHand = owner.settings.mainHand
            }
        }

        fun armor(owner: Player): Map<EquipmentSlot, ItemStack> {
            val hat = HatCollection.equipped(owner.uuid)?.appearance
            return EquipmentSlot.armors().associateWith { slot ->
                if (slot == EquipmentSlot.HELMET && hat != null) hat else owner.getEquipment(slot)
            }
        }
    }
}
