package net.aechronis.combat.managers

import net.aechronis.combat.Combat
import net.aechronis.combat.utils.Ray
import net.aechronis.server.modules.ModuleScheduler
import net.aechronis.utils.VisibilityRules
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.title.Title
import net.kyori.adventure.title.TitlePart
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityPose
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.MetadataDef
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.metadata.display.ItemDisplayMeta
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.entity.EntityDeathEvent
import net.minestom.server.event.inventory.InventoryOpenEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.event.player.PlayerMoveEvent
import net.minestom.server.event.player.PlayerPacketEvent
import net.minestom.server.event.player.PlayerPacketOutEvent
import net.minestom.server.event.player.PlayerRespawnEvent
import net.minestom.server.instance.Instance
import net.minestom.server.network.packet.client.play.ClientAttackPacket
import net.minestom.server.network.packet.client.play.ClientClickWindowPacket
import net.minestom.server.network.packet.client.play.ClientCreativeInventoryActionPacket
import net.minestom.server.network.packet.client.play.ClientInteractEntityPacket
import net.minestom.server.network.packet.client.play.ClientPickItemFromBlockPacket
import net.minestom.server.network.packet.client.play.ClientPickItemFromEntityPacket
import net.minestom.server.network.packet.client.play.ClientPlayerActionPacket
import net.minestom.server.network.packet.client.play.ClientPlayerBlockPlacementPacket
import net.minestom.server.network.packet.client.play.ClientPunchPacket
import net.minestom.server.network.packet.client.play.ClientSpectatorActionPacket
import net.minestom.server.network.packet.client.play.ClientStatusPacket
import net.minestom.server.network.packet.client.play.ClientTeleportToEntityPacket
import net.minestom.server.network.packet.client.play.ClientUseItemPacket
import net.minestom.server.network.packet.server.play.ChangeGameStatePacket
import net.minestom.server.network.packet.server.play.DeathCombatEventPacket
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket
import net.minestom.server.network.packet.server.play.RespawnPacket
import net.minestom.server.network.packet.server.play.UpdateHealthPacket
import net.minestom.server.tag.Tag
import net.minestom.server.timer.TaskSchedule
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows a player who died their own body for [net.aechronis.combat.CombatConfig.deathCamSeconds]
 * before they respawn.
 *
 * The player is dead on the server for all of that time, but their client is never told. A client
 * that knows it died has to be respawned, and a respawn puts a loading screen between the death
 * and whatever comes next. So the packets that carry the death are held back, the view leaves the
 * player through a camera that starts at their eyes, and the respawn that ends the count is
 * Minestom's own with only the client's reset left out.
 */
object DeathCam {
    private const val VISIBILITY_RULE_OWNER = "combat:death-cam"

    private const val CAMERA_DISTANCE = 5.0
    private const val CAMERA_ELEVATION = 35f
    private const val CAMERA_BLOCK_MARGIN = 0.4

    // How long the camera takes to reach a new spot, the first being the way out of the player's head.
    private const val CAMERA_GLIDE_TICKS = 5

    // The middle of a body lying on the ground.
    private const val BODY_HEIGHT = 0.4

    // Sides to film the body from: degrees around it from the way the player faced, and degrees above
    // the ground. The clearest wins and the first wins a tie, so the camera prefers to sit behind the
    // player. Straight down is for a body walled in on every side.
    private val CAMERA_ANGLES =
        listOf(180f, 135f, -135f, 90f, -90f, 45f, -45f, 0f).map { it to CAMERA_ELEVATION } + (0f to 90f)

    private val HEALTH_INDEX = MetadataDef.LivingEntity.HEALTH.index()
    private val POSE_INDEX = MetadataDef.POSE.index()

    /** A watching player as a save should store them: respawned, not lying dead where they fell. */
    class Respawned(
        val position: Pos,
        val health: Float,
        val food: Int,
        val foodSaturation: Float,
    )

    private class Session(
        /** Where the player was looking from when they died. */
        val eyes: Pos,
    ) {
        var begun = false
        var ticksLeft = 0
        var body: Entity? = null

        // A body only this player sees, for a death that left nothing to loot.
        var ownBody: Entity? = null
        var bodyAt: Pos? = null
        var camera: Entity? = null
        var cameraDirection = Vec.ZERO
        var filmedAt: Pos? = null

        // The client found out that it died after all, and waits to be respawned.
        var clientDied = false
    }

    private val sessions = ConcurrentHashMap<Player, Session>()

    // Players taking a blow that will kill them, until their death opens a session.
    private val dying = ConcurrentHashMap.newKeySet<Player>()

    // Players whose client must not see the respawn packet about to be sent to it.
    private val quietRespawns = ConcurrentHashMap.newKeySet<Player>()

    /** True from a player's death until they have respawned. */
    fun isActive(player: Player): Boolean = sessions.containsKey(player)

    // A combat logger is killed as they leave and never watches, but is saved as respawned all the same.
    private val combatLogged = Tag.Boolean("combat:combat_logged")

    internal fun combatLogged(player: Player) {
        player.setTag(combatLogged, true)
    }

    fun respawned(player: Player): Respawned? {
        if (!isActive(player) && player.getTag(combatLogged) != true) return null
        // What Player.respawn gives back.
        return Respawned(player.respawnPoint, player.getAttributeValue(Attribute.MAX_HEALTH).toFloat(), 20, 5f)
    }

    /** Films [body] for [player]'s death instead of a stand-in. */
    internal fun watchBody(
        player: Player,
        body: Entity,
    ) {
        sessions[player]?.body = body
    }

    // A combat logger is killed on the way out, and a spectator leaves no body.
    private fun watches(player: Player): Boolean =
        Combat.config.deathCamSeconds > 0 && player.isOnline && player.gameMode != GameMode.SPECTATOR

    // The health packet that kills the client is queued before the death event, and the connection
    // may send it before that event has opened a session. Seeing the blow coming closes the gap.
    private fun onDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        if (event.isCancelled || !watches(player)) return
        if (event.damage.amount >= player.health + player.additionalHearts) dying += player
    }

    private fun onDeath(event: PlayerDeathEvent) {
        val player = event.player
        if (watches(player)) {
            val eyeHeight = player.eyeHeight * player.getAttributeValue(Attribute.SCALE)
            sessions[player] = Session(player.position.add(0.0, eyeHeight, 0.0))
        }
        dying -= player
    }

    private fun onDied(event: EntityDeathEvent) {
        val player = event.entity as? Player ?: return
        val session = sessions[player] ?: return
        if (!session.begun) begin(player, session)
    }

    private fun begin(
        player: Player,
        session: Session,
    ) {
        session.begun = true
        session.ticksLeft = Combat.config.deathCamSeconds * 20
        VisibilityRules.set(player, VISIBILITY_RULE_OWNER) { false }
        // A chest left open would sit in front of the view.
        if (player.openInventory != null) player.closeInventory()
        // Only the client becomes a spectator, for its bare screen and idle hands. On the server the player is dead.
        player.sendPacket(ChangeGameStatePacket(ChangeGameStatePacket.Reason.CHANGE_GAMEMODE, GameMode.SPECTATOR.ordinal.toFloat()))
        film(player, session)
        player.showTitle(
            Title.title(
                Component.text("You died", NamedTextColor.RED),
                countdown(session.ticksLeft / 20),
                10,
                session.ticksLeft + 20,
                0,
            ),
        )
    }

    private fun film(
        player: Player,
        session: Session,
    ) {
        val instance = player.instance
        val body = session.body?.takeUnless { it.isRemoved } ?: layOwnBody(player, session)
        session.bodyAt = body.position
        val focus = body.position.add(0.0, BODY_HEIGHT, 0.0)
        session.cameraDirection =
            CAMERA_ANGLES
                .map { (around, above) -> direction(session.eyes.yaw + around, above) }
                .maxBy { reach(instance, focus, it) }

        val camera = Entity(EntityType.ITEM_DISPLAY)
        camera.isAutoViewable = false
        camera.updateViewableRule { it === player }
        val meta = camera.entityMeta as ItemDisplayMeta
        meta.isHasNoGravity = true
        meta.posRotInterpolationDuration = CAMERA_GLIDE_TICKS
        session.camera = camera
        // It opens on exactly what the player was seeing, and is sent out to the body from the next tick.
        camera.setInstance(instance, session.eyes)
        camera.addViewer(player)
        player.spectate(camera)
    }

    private fun layOwnBody(
        player: Player,
        session: Session,
    ): Entity {
        val body = Corpses.newBody(player)
        body.isAutoViewable = false
        body.updateViewableRule { it === player }
        session.body = body
        session.ownBody = body
        Corpses.lay(body, player.instance, player.position)
        body.addViewer(player)
        return body
    }

    private fun tick() {
        // Anyone still here survived the blow.
        dying.clear()
        for ((player, session) in sessions) {
            try {
                when {
                    // Left for good. Kept until now so that the save taken as they left still found them.
                    player.isRemoved && !player.isOnline -> sessions.remove(player, session)

                    // Leaving, or out of the world while their client is configured again.
                    player.isRemoved || !player.isOnline -> Unit

                    else -> watch(player, session)
                }
            } catch (error: Throwable) {
                // Minestom drops a repeating task that throws, which would strand every watcher.
                MinecraftServer.getExceptionManager().handleException(error)
                runCatching { finish(player, session, quiet = false) }
                sessions.remove(player, session)
            }
        }
    }

    private fun watch(
        player: Player,
        session: Session,
    ) {
        if (!session.begun) begin(player, session)
        follow(session)
        if (session.ticksLeft % 20 == 0) {
            // In case the client did not take the camera, or lost it.
            session.camera?.let(player::spectate)
            player.sendTitlePart(TitlePart.SUBTITLE, countdown(session.ticksLeft / 20))
        }
        // A client that knows it died is on its death screen, and only a real respawn gets it off.
        if (--session.ticksLeft <= 0) finish(player, session, quiet = !session.clientDied)
    }

    /** Moves the camera out to the body, and after it while it is still sliding or falling. */
    private fun follow(session: Session) {
        val camera = session.camera ?: return
        val instance = camera.instance ?: return
        session.body?.takeUnless { it.isRemoved }?.let { session.bodyAt = it.position }
        val bodyAt = session.bodyAt ?: return
        if (bodyAt == session.filmedAt) return
        session.filmedAt = bodyAt
        camera.teleport(vantage(instance, bodyAt, session.cameraDirection))
    }

    private fun direction(
        around: Float,
        above: Float,
    ): Vec = Pos(0.0, 0.0, 0.0, around, -above).direction()

    /** How far the camera can back away from [focus] along [direction] and still see it. */
    private fun reach(
        instance: Instance,
        focus: Point,
        direction: Vec,
    ): Double {
        val blocked = Ray(focus, direction.mul(CAMERA_DISTANCE)).firstBlock(instance)?.t ?: return CAMERA_DISTANCE
        // Short of the block, and never past it however close it is.
        return maxOf(blocked - CAMERA_BLOCK_MARGIN, blocked / 2)
    }

    private fun vantage(
        instance: Instance,
        body: Pos,
        direction: Vec,
    ): Pos {
        val focus = body.add(0.0, BODY_HEIGHT, 0.0)
        return focus.add(direction.mul(reach(instance, focus, direction))).withLookAt(focus)
    }

    private fun countdown(seconds: Int): Component = Component.text("Respawning in ${seconds}s", NamedTextColor.GRAY)

    /**
     * Respawns the player. A [quiet] respawn keeps the respawn packet from the client, which then
     * sees itself moved to the respawn point with no loading screen.
     */
    private fun finish(
        player: Player,
        session: Session,
        quiet: Boolean,
    ) {
        sessions.remove(player, session)
        try {
            if (player.isDead) {
                if (quiet) quietRespawns += player
                player.respawn()
            }
        } finally {
            // Only after the respawn's teleport. The blow that killed the player has been pushing their client along
            // unreported, and with its own view back it would report that spot first: Grim takes it for a cheat.
            dismiss(player, session)
            // Lifted last, so that others first see the player where they respawned.
            VisibilityRules.remove(player, VISIBILITY_RULE_OWNER)
            Combat.grantRespawnProtection(player)
        }
    }

    /** Gives the client its own view and game mode back. */
    private fun dismiss(
        player: Player,
        session: Session,
    ) {
        session.camera?.let { camera ->
            session.camera = null
            player.stopSpectating()
            camera.remove()
        }
        session.ownBody?.remove()
        session.ownBody = null
        session.body = null
        if (!session.begun) return
        player.clearTitle()
        player.sendPacket(ChangeGameStatePacket(ChangeGameStatePacket.Reason.CHANGE_GAMEMODE, player.gameMode.ordinal.toFloat()))
    }

    // Something else respawned the player in the middle of the watch, which ends it.
    private fun onRespawn(event: PlayerRespawnEvent) {
        val player = event.player
        val session = sessions.remove(player) ?: return
        dismiss(player, session)
        VisibilityRules.remove(player, VISIBILITY_RULE_OWNER)
    }

    private fun onMove(event: PlayerMoveEvent) {
        // A client whose view is on the camera does not move. One that is not, or will not, stays put anyway.
        if (isActive(event.player) && !event.newPosition.samePoint(event.player.position)) event.isCancelled = true
    }

    private fun onPacket(event: PlayerPacketEvent) {
        val player = event.player
        val session = sessions[player] ?: return
        when (val packet = event.packet) {
            // Only a client that learned of its death asks for this. It is respawned with the count like
            // anyone else, or asking would be a way to skip the wait.
            is ClientStatusPacket -> {
                if (packet.action == ClientStatusPacket.Action.PERFORM_RESPAWN) {
                    event.isCancelled = true
                    session.clientDied = true
                }
            }

            // Minestom lets the dead hit, use and loot like anyone else, and the camera points at the player's own body.
            is ClientPunchPacket, is ClientAttackPacket, is ClientInteractEntityPacket, is ClientPlayerBlockPlacementPacket,
            is ClientUseItemPacket, is ClientSpectatorActionPacket, is ClientTeleportToEntityPacket,
            -> {
                event.isCancelled = true
            }

            is ClientPlayerActionPacket, is ClientClickWindowPacket, is ClientCreativeInventoryActionPacket,
            is ClientPickItemFromBlockPacket, is ClientPickItemFromEntityPacket,
            -> {
                event.isCancelled = true
                // The client has already moved the item on its side.
                player.inventory.update(player)
            }

            else -> Unit
        }
    }

    /** Keeps the death, and later the respawn, from the client. Runs on the connection's thread. */
    private fun onPacketOut(event: PlayerPacketOutEvent) {
        if (event.isCancelled) return
        val player = event.player
        when (val packet = event.packet) {
            is RespawnPacket -> {
                if (quietRespawns.remove(player)) event.isCancelled = true
            }

            is DeathCombatEventPacket -> {
                if (hidesDeath(player)) event.isCancelled = true
            }

            is UpdateHealthPacket -> {
                if (packet.health <= 0f && hidesDeath(player)) event.isCancelled = true
            }

            is EntityMetaDataPacket -> {
                if (packet.entityId == player.entityId && hidesDeath(player)) hideDeath(event, packet)
            }

            else -> Unit
        }
    }

    private fun hidesDeath(player: Player): Boolean = sessions.containsKey(player) || dying.contains(player)

    /** The client also reads its own health and pose from its entity's metadata. */
    private fun hideDeath(
        event: PlayerPacketOutEvent,
        packet: EntityMetaDataPacket,
    ) {
        val harmless =
            packet.entries.filterNot { (index, entry) ->
                (index == HEALTH_INDEX && (entry.value() as Float) <= 0f) || (index == POSE_INDEX && entry.value() == EntityPose.DYING)
            }
        if (harmless.size == packet.entries.size) return
        event.isCancelled = true
        if (harmless.isNotEmpty()) event.player.sendPacket(EntityMetaDataPacket(packet.entityId, harmless))
    }

    private fun onInventoryOpen(event: InventoryOpenEvent) {
        if (isActive(event.player)) event.isCancelled = true
    }

    private fun onDisconnect(event: PlayerDisconnectEvent) {
        val player = event.player
        dying -= player
        quietRespawns -= player
        // The session itself is dropped by the tick, after the save this event also triggers.
        val session = sessions[player] ?: return
        dismiss(player, session)
        VisibilityRules.remove(player, VISIBILITY_RULE_OWNER)
    }

    fun init() {
        // After everything that can still change the damage.
        Combat.lowPriorityEventNode.addListener(EntityDamageEvent::class.java, DeathCam::onDamage)
        // Ahead of CorpseListener, which hands over the body it lays.
        Combat.highPriorityEventNode.addListener(PlayerDeathEvent::class.java, DeathCam::onDeath)
        Combat.eventNode.addListener(EntityDeathEvent::class.java, DeathCam::onDied)
        Combat.eventNode.addListener(PlayerRespawnEvent::class.java, DeathCam::onRespawn)
        Combat.highPriorityEventNode.addListener(PlayerPacketEvent::class.java, DeathCam::onPacket)
        // Ahead of Grim, which then never sees a death the client did not.
        Combat.highPriorityEventNode.addListener(PlayerPacketOutEvent::class.java, DeathCam::onPacketOut)
        Combat.eventNode.addListener(PlayerMoveEvent::class.java, DeathCam::onMove)
        Combat.eventNode.addListener(InventoryOpenEvent::class.java, DeathCam::onInventoryOpen)
        Combat.eventNode.addListener(PlayerDisconnectEvent::class.java, DeathCam::onDisconnect)
        ModuleScheduler.buildTask(DeathCam::tick).repeat(TaskSchedule.tick(1)).schedule()
    }

    /** Respawns every watcher now; nothing would end their count once the module is gone. */
    fun shutdown() {
        val watching = sessions.toMap()
        var failure: Throwable? = null
        for ((player, session) in watching) {
            try {
                // The packet filter goes with the module, so the client gets the respawn in full.
                if (!player.isRemoved) finish(player, session, quiet = false)
            } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        sessions.clear()
        dying.clear()
        quietRespawns.clear()
        failure?.let { throw it }
    }
}
