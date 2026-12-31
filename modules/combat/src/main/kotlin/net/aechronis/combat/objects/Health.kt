package net.aechronis.combat.objects

class Health(
    health: Float,
    damageByAmmoType: Map<AmmoTypes, Float>,
    /** Share of a hit's own damage taken, for types without a fixed amount in [damageByAmmoType]. */
    damageMultipliers: Map<AmmoTypes, Float> = emptyMap(),
) {
    val maxHealth: Float = health
    val damageByAmmoType: Map<AmmoTypes, Float> = damageByAmmoType.toMap()
    val damageMultipliers: Map<AmmoTypes, Float> = damageMultipliers.toMap()

    var health: Float = health
        private set

    /** Types in neither map do nothing. */
    fun takeHp(
        ammoType: AmmoTypes,
        amount: Float,
    ): Boolean {
        val damage = damageByAmmoType[ammoType] ?: damageMultipliers[ammoType]?.times(amount) ?: return false
        health = (health - damage).coerceAtLeast(0f)
        return health <= 0f
    }

    /** Restores persisted health while preserving this definition's configured maximum. */
    internal fun restore(amount: Float) {
        health = amount.coerceIn(0f, maxHealth)
    }

    internal fun fresh(): Health = Health(maxHealth, damageByAmmoType, damageMultipliers)
}
