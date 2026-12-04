package net.aechronis.punishments

import net.luckperms.api.LuckPermsProvider
import net.luckperms.api.query.QueryOptions
import java.util.UUID

/**
 * Staff rank by LuckPerms group weight (`/lp group <group> setweight <n>`), so lower ranks can't act on higher ones.
 * A player's weight is the highest weight among their groups; players without weighted groups count as 0.
 */
internal object RankGate {
    /** Blocking: may load the user's data. */
    fun weight(uuid: UUID): Int {
        val lp = LuckPermsProvider.get()
        val user = lp.userManager.getUser(uuid) ?: lp.userManager.loadUser(uuid).join()
        // Rank is identity, not a power: nonContextual counts staff groups attached with staffmode=true while staff mode is off.
        return user.getInheritedGroups(QueryOptions.nonContextual()).maxOfOrNull { it.weight.orElse(0) } ?: 0
    }

    /** Whether [staff] (null is the console) outranks [target]. Anyone may act on a target without a staff weight. Blocking. */
    fun outranks(
        staff: UUID?,
        target: UUID,
    ): Boolean {
        if (staff == null) return true
        return try {
            val theirs = weight(target)
            theirs == 0 || weight(staff) > theirs
        } catch (error: Exception) {
            System.err.println("[Punishments] Rank check failed, denying: $error")
            false
        }
    }
}
