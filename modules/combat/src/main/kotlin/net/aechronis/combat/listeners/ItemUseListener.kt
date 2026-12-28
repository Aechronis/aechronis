package net.aechronis.combat.listeners

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.Item
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.item.PlayerBeginItemUseEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerTickEvent
import net.minestom.server.item.ItemStack

/**
 * Minestom keeps an item in use after the server moves it out of the hand or its holder dies, and the client
 * sends no release. That would leave a shield raised or a throwable held forever.
 */
object ItemUseListener {
    private fun typeOf(item: ItemStack): String = Item.getFromItemStack(item)?.name ?: item.material().name()

    private fun onBeginItemUse(event: PlayerBeginItemUseEvent) {
        Combat.playerStates.getOrCreate(event.player).usedItemType = typeOf(event.itemStack)
    }

    private fun onTick(event: PlayerTickEvent) {
        val player = event.player
        val state = Combat.playerStates[player] ?: return
        val hand = player.itemUseHand?.takeIf { player.isUsingItem }
        if (hand == null) {
            state.clearThrowable()
        } else if (typeOf(player.getItemInHand(hand)) != state.usedItemType) {
            stopUsing(player)
        }
    }

    private fun stopUsing(player: Player) {
        Combat.playerStates[player]?.clearThrowable()
        player.refreshActiveHand(false, player.itemUseHand == PlayerHand.OFF, false)
        player.clearItemUse()
    }

    fun init() {
        // Low priority, so a use another listener refused is not recorded.
        Combat.lowPriorityEventNode.addListener(PlayerBeginItemUseEvent::class.java, ItemUseListener::onBeginItemUse)
        Combat.eventNode.addListener(PlayerTickEvent::class.java, ItemUseListener::onTick)
        Combat.eventNode.addListener(PlayerDeathEvent::class.java) { stopUsing(it.player) }
    }
}
