package net.aechronis.server.weapons

import net.aechronis.combat.objects.Melee
import net.aechronis.combat.objects.Throwable
import net.aechronis.horses.managers.Horses
import net.kyori.adventure.sound.Sound
import net.minestom.server.entity.Player
import net.minestom.server.item.ItemAnimation
import net.minestom.server.potion.Potion
import net.minestom.server.potion.PotionEffect
import net.minestom.server.sound.SoundEvent

private const val SLOW_TICKS = 200

// DURABILITY: undecided, unbreakable for now.
internal val javelin =
    Throwable(
        name = "javelin",
        itemName = title("Javelin"),
        itemLore =
            listOf(
                ability("Thrown: Slowness II for 10s"),
                ability("Thrown hits dismount riders"),
                ability("3 throws, then a 20s cooldown"),
                ability("Cannot be thrown while mounted"),
            ),
        itemModel = model("javelin"),
        projectileModel = model("javelin-flight"),
        // Charges, flies and lands like a vanilla trident, but stays in hand.
        vanillaFlight = true,
        throwSpeed = 2.5,
        gravity = 0.05,
        useAnimation = ItemAnimation.TRIDENT,
        throwCooldownMillis = 20_000L,
        throwsPerCooldown = 3,
        mountable = false,
        // Weak on purpose: it is meant to be thrown.
        melee = Melee(name = "javelin", itemName = title("Javelin"), damage = 1.7, attackSpeed = 1 / 0.9),
        throwSound = SoundEvent.ITEM_TRIDENT_THROW,
        onImpact = {
            val sound = if (it.target == null) SoundEvent.ITEM_TRIDENT_HIT_GROUND else SoundEvent.ITEM_TRIDENT_HIT
            it.instance.playSound(Sound.sound(sound, Sound.Source.NEUTRAL, 1F, 1F), it.point)
            rangedHit(
                it,
                damage = 6F,
                knockback = ARROW_KNOCKBACK,
                effect = Potion(PotionEffect.SLOWNESS, 1, SLOW_TICKS, Potion.ICON_FLAG),
                onHurt = { hurt -> if (hurt is Player) Horses.dismount(hurt) },
            )
        },
    )
