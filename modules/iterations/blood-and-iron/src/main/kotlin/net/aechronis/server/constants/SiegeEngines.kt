package net.aechronis.server.constants

import net.aechronis.combat.objects.Ammo
import net.aechronis.combat.objects.AmmoTypes
import net.aechronis.combat.objects.BatteringRam
import net.aechronis.combat.objects.Cannon
import net.aechronis.combat.objects.Health
import net.aechronis.combat.objects.Hitbox
import net.aechronis.combat.objects.HitboxPart
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.ShulkerHitbox
import net.aechronis.combat.objects.SiegeImpact
import net.aechronis.combat.objects.VehicleSeat
import net.aechronis.combat.objects.VehicleSeatRole
import net.aechronis.server.objects.BallistaParts
import net.aechronis.server.objects.CatapultParts
import net.aechronis.server.weapons.ability
import net.aechronis.server.weapons.title
import net.minestom.server.coordinate.Vec

/** Kills anyone from full health through a full heavy set. */
private const val LETHAL_DAMAGE = 1_000F

/**
 * Siege engines, weakest first. A stone destroys any of them and a bolt needs two hits, so keep every health value
 * above a bolt's 200 damage and at most a stone's 400.
 */
object SiegeEngines {
    val ballistaBolt =
        Ammo(
            name = "ballista-bolt",
            ammoType = AmmoTypes.SIEGE,
            itemName = title("Ballista Bolt"),
        )

    val catapultStone =
        Ammo(
            name = "catapult-stone",
            ammoType = AmmoTypes.SIEGE,
            itemName = title("Catapult Stone"),
        )

    private val ramHull =
        HitboxPart(
            offset = Vec(0.0, -0.05, 0.0),
            size = Vec(1.22, 1.55, 1.97),
        )

    val batteringRam =
        BatteringRam(
            name = "battering-ram",
            itemName = title("Battering Ram"),
            itemLore =
                listOf(
                    ability("Needs 4 crew, faster with 5 and 6"),
                    ability("Shelters its crew from all damage"),
                    ability("Jump to swing: breaks blocks up close"),
                ),
            scale = 2.4615,
            hitbox =
                Hitbox(
                    listOf(
                        ramHull,
                        // The beam, high enough to pass over a one-block step before the wheels climb it.
                        HitboxPart(
                            offset = Vec(0.0, -0.415, 2.395),
                            size = Vec(0.28, 0.165, 0.425),
                        ),
                    ),
                ),
            health =
                Health(
                    400F,
                    emptyMap(),
                    mapOf(AmmoTypes.ARROW to 0.4F, AmmoTypes.MELEE to 2F, AmmoTypes.SIEGE to 1F),
                ),
            placeTime = 20000,
            seats =
                listOf(
                    VehicleSeat(
                        "lead",
                        "Lead",
                        VehicleSeatRole.DRIVER,
                        Vec(0.6, -1.6, 1.0),
                        standing = true,
                        exitOffset = Vec(1.75, -1.6, 1.0),
                    ),
                    VehicleSeat(
                        "crew-2",
                        "Crew",
                        VehicleSeatRole.CREW,
                        Vec(-0.6, -1.6, 1.0),
                        standing = true,
                        exitOffset = Vec(-1.75, -1.6, 1.0),
                    ),
                    VehicleSeat(
                        "crew-3",
                        "Crew",
                        VehicleSeatRole.CREW,
                        Vec(0.6, -1.6, 0.0),
                        standing = true,
                        exitOffset = Vec(1.75, -1.6, 0.0),
                    ),
                    VehicleSeat(
                        "crew-4",
                        "Crew",
                        VehicleSeatRole.CREW,
                        Vec(-0.6, -1.6, 0.0),
                        standing = true,
                        exitOffset = Vec(-1.75, -1.6, 0.0),
                    ),
                    VehicleSeat(
                        "crew-5",
                        "Crew",
                        VehicleSeatRole.CREW,
                        Vec(0.6, -1.6, -1.0),
                        standing = true,
                        exitOffset = Vec(1.75, -1.6, -1.0),
                    ),
                    VehicleSeat(
                        "crew-6",
                        "Crew",
                        VehicleSeatRole.CREW,
                        Vec(-0.6, -1.6, -1.0),
                        standing = true,
                        exitOffset = Vec(-1.75, -1.6, -1.0),
                    ),
                ),
            speedByCrew = listOf(0.05, 0.06, 0.075),
            swingCooldown = 8000,
            beamOffset = Vec(0.0, -0.42, 1.9),
            reach = 2.1,
            vehicleDamage = 100F,
            // Just ahead of the shield planks, which block the lead's own view.
            sightOffset = Vec(0.0, 0.15, 1.9),
            // Nobody needs to stand on the beam.
            collisionHitbox = ShulkerHitbox.fromHitbox(Hitbox(listOf(ramHull))),
        )

    val ballista =
        Cannon(
            name = "ballista",
            itemName = title("Ballista"),
            itemLore =
                listOf(
                    ability("A direct hit kills, even through a shield"),
                    ability("Destroys any siege engine in 2 hits"),
                    ability("Does not break blocks"),
                ),
            barrelParts = BallistaParts.all,
            scale = 1.6,
            hitbox =
                Hitbox(
                    listOf(
                        HitboxPart(
                            offset = Vec(0.0, 0.1835, 0.0),
                            size = Vec(0.85, 0.9166, 1.4),
                        ),
                    ),
                ),
            health =
                Health(
                    250F,
                    emptyMap(),
                    mapOf(AmmoTypes.ARROW to 1F, AmmoTypes.MELEE to 5F, AmmoTypes.SIEGE to 1F),
                ),
            placeTime = 5000,
            ammo = ballistaBolt,
            maxAmmo = 1,
            projectileModel = ballistaBolt.itemModel,
            projectileName = title("Ballista"),
            projectileSpeed = 6.0,
            // Falls about 0.15 blocks in 100.
            projectileGravity = 0.001,
            projectileExplosionRadius = 0,
            projectileExplosionFire = 0.0,
            projectileExplosionDamage = 0F,
            barrelTipOffset = Vec(0.0, 0.585, 2.0),
            // Level with the bore, just over the torsion frame.
            sightOffset = Vec(0.0, 1.25, -0.9),
            // Far enough back to see the winch, with feet on the ground.
            seats =
                listOf(
                    VehicleSeat(
                        "operator",
                        "Artillery operator",
                        VehicleSeatRole.OPERATOR,
                        Vec(0.0, -0.7331, BallistaParts.operatorEye.z),
                        standing = true,
                    ),
                ),
            operatorEye = BallistaParts.operatorEye,
            operatorArms = BallistaParts.operatorArms,
            minPitch = -20F,
            maxPitch = 10F,
            reloadTime = 10000,
            projectileTrailParticle = null,
            projectileMaxRange = 128.0,
            moveSpeed = 0.035,
            turnSpeed = 0.6F,
            traverseSpeed = 1F,
            maxYaw = 30F,
            siege = SiegeImpact(directDamage = LETHAL_DAMAGE, vehicleDamage = 200F),
        )

    val catapult =
        Cannon(
            name = "catapult",
            itemName = title("Catapult"),
            itemLore =
                listOf(
                    ability("Breaks a 3x3x3 of blocks"),
                    ability("A direct hit kills, and the splash hurts"),
                    ability("Destroys any siege engine in 1 hit"),
                    ability("Cannot hit anything close"),
                ),
            // The whole engine turns with the carriage, so nothing is left to show as the barrel.
            barrelModel = "aechronis:invisible",
            barrelParts = CatapultParts.all,
            operatorArms = CatapultParts.operatorArms,
            operatorPitch = CatapultParts::operatorPitch,
            partsOnCarriage = true,
            throwing = CatapultParts.throwing,
            scale = 2.2631,
            hitbox =
                Hitbox(
                    listOf(
                        HitboxPart(
                            offset = Vec(0.0, -1.3095, 0.0),
                            size = Vec(1.1, 1.3, 1.9),
                        ),
                    ),
                ),
            health =
                Health(
                    300F,
                    emptyMap(),
                    mapOf(AmmoTypes.ARROW to 1F, AmmoTypes.MELEE to 5F, AmmoTypes.SIEGE to 1F),
                ),
            placeTime = 5000,
            ammo = catapultStone,
            maxAmmo = 1,
            projectileModel = catapultStone.itemModel,
            projectileName = title("Catapult"),
            projectileSpeed = 2.2,
            projectileExplosionRadius = 4,
            projectileExplosionFire = 0.0,
            projectileExplosionDamage = 30F,
            // Within a block of where the sling lets go, at every elevation.
            barrelTipOffset = Vec(0.0, 3.15, 1.83),
            sightOffset = Vec(0.0, 1.5, 0.0),
            minPitch = -CatapultParts.HIGHEST,
            maxPitch = -CatapultParts.LOWEST,
            reloadTime = 20000,
            // Behind the sling bed.
            seats =
                listOf(
                    VehicleSeat("operator", "Catapult operator", VehicleSeatRole.OPERATOR, CatapultParts.station, standing = true),
                ),
            projectileTrailParticle = null,
            projectileMaxRange = 256.0,
            moveSpeed = 0.03,
            turnSpeed = 1F,
            maxYaw = 10F,
            siege = SiegeImpact(directDamage = LETHAL_DAMAGE, vehicleDamage = 400F, blockOffsets = SiegeImpact.CUBE),
        )

    val all: List<Item> = listOf(batteringRam, ballista, catapult, ballistaBolt, catapultStone)
}
