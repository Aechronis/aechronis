package net.aechronis.economy

import net.aechronis.economy.commands.BalanceCommand
import net.aechronis.economy.commands.BlockShopCommand
import net.aechronis.economy.commands.MiningBoostCommand
import net.aechronis.server.modules.ModuleCommands
import net.aechronis.server.modules.ModuleEvents
import net.aechronis.server.modules.ModuleStartupTimings.measure
import net.aechronis.utils.Command
import net.aechronis.utils.events.logActivity
import net.aechronis.vanilla.managers.Storage
import net.aechronis.vanilla.objects.StorageContents
import net.kyori.adventure.key.Key
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.command.CommandSender
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Vec
import net.minestom.server.dialog.Dialog
import net.minestom.server.dialog.DialogAction
import net.minestom.server.dialog.DialogActionButton
import net.minestom.server.dialog.DialogAfterAction
import net.minestom.server.dialog.DialogBody
import net.minestom.server.dialog.DialogInput
import net.minestom.server.dialog.DialogMetadata
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.EventDispatcher
import net.minestom.server.event.EventNode
import net.minestom.server.event.inventory.InventoryCloseEvent
import net.minestom.server.event.inventory.InventoryPreClickEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.event.player.PlayerCustomClickEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.inventory.Inventory
import net.minestom.server.inventory.InventoryType
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val BLOCK_BARREL_COST = 20L
private const val BLOCKS_PER_PAGE = 45
private const val AMOUNT_KEY = "amount"
private const val TOKEN_KEY = "token"
private val BOOST_SELECT_ACTION = Key.key("gems", "boost_select")
private val BOOST_CONFIRM_ACTION = Key.key("gems", "boost_confirm")
private val CANCEL_ACTION = Key.key("gems", "cancel")
private val transactionTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

object Economy {
    fun rememberPlayer(player: Player) {
        repository.rememberPlayer(player.uuid, player.username)
        coins.rememberPlayer(player.uuid)
    }

    fun coinBalance(uuid: UUID): Long? = coins.balance(uuid)

    /** [reason] makes it an `economy` log row; mining rewards pass none (frequent, and the audit diffs balances). */
    fun addCoins(
        player: Player,
        amount: Long,
        reason: String? = null,
    ): Long {
        require(amount > 0L) { "Coin reward must be positive" }
        rememberPlayer(player)
        val balance = checkNotNull(coins.add(player.uuid, amount)) { "Could not credit coins to ${player.username}" }
        reason?.let { logEconomy(null, player.uuid, amount, "coins", it) }
        return balance
    }

    fun removeCoins(
        uuid: UUID,
        amount: Long,
        reason: String? = null,
    ): Boolean =
        coins.remove(uuid, amount).also { removed ->
            if (removed &&
                reason != null
            ) {
                logEconomy(null, uuid, -amount, "coins", reason)
            }
        }

    /** Offline-safe, keyed by UUID. Null if the player has never joined. */
    fun balance(uuid: UUID): Long? = repository.balance(uuid)

    /**
     * Resolves a command target who may be offline: an online name, a UUID with or without dashes
     * (the player need not have joined yet), or the last known name of a player who joined before.
     */
    fun resolvePlayer(query: String): KnownPlayer? {
        MinecraftServer.getConnectionManager().onlinePlayers.firstOrNull { it.username.equals(query, ignoreCase = true) }?.let {
            return KnownPlayer(it.uuid, it.username)
        }
        val uuid = parseUuid(query)
        val account = if (uuid == null) repository.findPlayer(query) else repository.findPlayer(uuid)
        return when {
            account != null -> KnownPlayer(account.uuid, account.name.ifEmpty { account.uuid.toString() })
            uuid != null -> KnownPlayer(uuid, uuid.toString())
            else -> null
        }
    }

    /** Atomic debit plus transaction row (product <= 64 chars). Null if funds are short or the player is unknown. */
    fun charge(
        uuid: UUID,
        product: String,
        cost: Long,
    ): UUID? = purchase(uuid, product, cost)

    /** Returns false if the player row vanished. */
    fun refund(
        uuid: UUID,
        amount: Long,
    ): Boolean = adjust(null, uuid, amount, "refund") != null

    private fun purchase(
        uuid: UUID,
        product: String,
        cost: Long,
    ): UUID? = repository.purchase(uuid, product, cost)?.also { logEconomy(null, uuid, -cost, "gems", "purchase $product") }

    /** A gem change outside a purchase, logged with who made it ([actor], null for the system or the player). */
    internal fun adjust(
        actor: CommandSender?,
        uuid: UUID,
        delta: Long,
        reason: String,
    ): Long? = repository.adjust(uuid, delta)?.also { logEconomy(actor, uuid, delta, "gems", reason) }

    /**
     * An `economy` activity row: the [target]'s balance moved by [delta]. The actor is [actor] (an admin), else
     * the target when online (their own purchase), else `#system`.
     */
    private fun logEconomy(
        actor: CommandSender?,
        target: UUID,
        delta: Long,
        currency: String,
        reason: String,
    ) {
        val online = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(target)
        val by = actor ?: online
        val sign = if (delta > 0) "+" else ""
        logActivity(
            "economy",
            by,
            target,
            online?.username ?: target.toString(),
            "$sign$delta $currency $reason",
            actorName = if (by == null) "#system" else null,
        )
    }

    fun grantReward(
        player: Player,
        amount: Long,
        deliver: () -> Boolean,
    ): Boolean {
        require(amount > 0L) { "Gem reward must be positive" }
        repository.rememberPlayer(player.uuid, player.username)
        if (repository.adjust(player.uuid, amount) == null) return false

        var delivered = false
        try {
            delivered = deliver()
            return delivered
        } finally {
            if (!delivered) {
                check(repository.adjust(player.uuid, -amount) != null) {
                    "Could not roll back an undelivered gem reward for ${player.username}"
                }
            }
        }
    }

    private val initialized = AtomicBoolean()
    private val sessions = ConcurrentHashMap<UUID, ShopSession>()
    private val repository = GemRepository()
    private val coins = CoinRepository()
    lateinit var eventNode: EventNode<net.minestom.server.event.Event>
        private set
    private var commands: List<Command> = emptyList()

    @Synchronized
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        try {
            measure("Shop listeners") {
                eventNode = EventNode.all("economy")
                eventNode.addListener(InventoryPreClickEvent::class.java, ::onInventoryClick)
                eventNode.addListener(InventoryCloseEvent::class.java, ::onInventoryClose)
                eventNode.addListener(PlayerCustomClickEvent::class.java, ::onCustomClick)
                eventNode.addListener(PlayerDisconnectEvent::class.java) { event -> sessions.remove(event.player.uuid) }
                ModuleEvents.addChild(MinecraftServer.getGlobalEventHandler(), eventNode)
            }
            measure("Commands") {
                commands =
                    listOf(
                        GemCommand(repository),
                        GemShopCommand(),
                        BalanceCommand(repository),
                        BlockShopCommand(),
                        MiningBoostCommand(),
                    )
                commands.forEach(ModuleCommands::register)
            }
        } catch (error: Throwable) {
            shutdown()
            throw error
        }
    }

    @Synchronized
    fun shutdown() {
        if (!initialized.get()) return

        if (this::eventNode.isInitialized) {
            MinecraftServer.getGlobalEventHandler().removeChild(eventNode)
        }
        val commandManager = ModuleCommands
        commands.forEach { command -> commandManager.unregister(command) }
        commands = emptyList()
        val activeSessions = sessions.toMap()
        activeSessions.forEach { (uuid, session) ->
            MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid)?.let { player ->
                if (session.inventory != null && player.openInventory === session.inventory) player.closeInventory()
                player.closeDialog()
            }
        }
        sessions.clear()
        coins.close()
        repository.close()
        initialized.set(false)
    }

    fun openShop(player: Player) {
        repository.rememberPlayer(player.uuid, player.username)
        val inventory = Inventory(InventoryType.CHEST_3_ROW, Component.text("Gem Shop", NamedTextColor.DARK_AQUA))
        inventory.setItemStack(
            13,
            item(Material.DIAMOND_PICKAXE, "Mining boost", NamedTextColor.GREEN, "2x–5x for one hour", "500–1500 gems"),
        )
        inventory.setItemStack(15, item(Material.GOLDEN_PICKAXE, "Haste", NamedTextColor.YELLOW, "1x–2x for one hour", "500–1500 gems"))
        inventory.setItemStack(
            22,
            item(Material.BARREL, "Barrel of blocks", NamedTextColor.AQUA, "20 gems", "Select a survival block"),
        )
        sessions[player.uuid] = ShopSession(ShopScreen.MAIN, inventory = inventory)
        if (!player.openInventory(inventory)) sessions.remove(player.uuid)
    }

    private fun onInventoryClick(event: InventoryPreClickEvent) {
        val player = event.player
        val session = sessions[player.uuid] ?: return
        val inventory = session.inventory ?: return
        if (player.openInventory !== inventory) return
        event.isCancelled = true
        if (event.inventory !== inventory) return

        when (session.screen) {
            ShopScreen.MAIN -> {
                when (event.slot) {
                    13 -> openBoostSelector(player, session, BoostType.MINING)
                    15 -> openBoostSelector(player, session, BoostType.HASTE)
                    22 -> buyBlockBarrel(player, session)
                }
            }

            ShopScreen.BLOCKS -> {
                handleBlockClick(player, session, event.slot)
            }

            else -> return
        }
    }

    private fun onInventoryClose(event: InventoryCloseEvent) {
        val session = sessions[event.player.uuid] ?: return
        if (event.inventory === session.inventory) sessions.remove(event.player.uuid, session)
    }

    private fun openBoostSelector(
        player: Player,
        session: ShopSession,
        type: BoostType,
    ) {
        session.inventory = null
        player.closeInventory()
        session.screen = ShopScreen.BOOST_SELECT
        session.boostType = type
        session.token = UUID.randomUUID().toString()
        player.showDialog(boostSelectorDialog(session.token, type))
    }

    private fun onCustomClick(event: PlayerCustomClickEvent) {
        if (event.key !in setOf(BOOST_SELECT_ACTION, BOOST_CONFIRM_ACTION, CANCEL_ACTION)) return
        val player = event.player
        val session = sessions[player.uuid] ?: return
        val payload = event.payload as? CompoundBinaryTag ?: return
        if (payload.getString(TOKEN_KEY) != session.token) return
        if (event.key == CANCEL_ACTION) {
            sessions.remove(player.uuid, session)
            return
        }

        when (event.key) {
            BOOST_SELECT_ACTION -> handleBoostSelection(player, session, payload.getString(AMOUNT_KEY))
            BOOST_CONFIRM_ACTION -> confirmBoost(player, session)
        }
    }

    private fun handleBoostSelection(
        player: Player,
        session: ShopSession,
        input: String,
    ) {
        val type = session.boostType ?: return
        val multiplier = input.toIntOrNull()
        if (multiplier == null || multiplier !in type.range) return
        session.amount = multiplier
        session.screen = ShopScreen.BOOST_CONFIRM
        session.token = UUID.randomUUID().toString()
        player.showDialog(confirmDialog(session.token, "${type.label} ${multiplier}x for one hour", type.price(multiplier)))
    }

    private fun confirmBoost(
        player: Player,
        session: ShopSession,
    ) {
        val type = session.boostType ?: return
        val multiplier = session.amount
        if (session.screen != ShopScreen.BOOST_CONFIRM || multiplier !in type.range) return
        val price = type.price(multiplier)
        val transaction = purchase(player.uuid, "${type.command}:$multiplier:1h", price)
        if (transaction == null) {
            sessions.remove(player.uuid, session)
            player.sendMessage(Component.text("You need $price gems for this boost.", NamedTextColor.RED))
            return
        }

        MiningBoostManager
            .addBoost(type.command, multiplier, 3_600_000L)
            .onSuccess {
                sessions.remove(player.uuid, session)
                player.sendMessage(
                    Component.text(
                        "${type.label} ${multiplier}x activated for one hour. Transaction ID: $transaction",
                        NamedTextColor.GREEN,
                    ),
                )
            }.onFailure { error ->
                adjust(null, player.uuid, price, "refund boost")
                sessions.remove(player.uuid, session)
                player.sendMessage(
                    Component.text("Boost could not be activated; your gems were refunded: ${error.message}", NamedTextColor.RED),
                )
            }
    }

    private fun buyBlockBarrel(
        player: Player,
        session: ShopSession,
    ) {
        openBlocks(player, session, 0)
    }

    private fun openBlocks(
        player: Player,
        session: ShopSession,
        requestedPage: Int,
    ) {
        val lastPage = ((nonOreBlocks.size - 1) / BLOCKS_PER_PAGE).coerceAtLeast(0)
        val page = requestedPage.coerceIn(0, lastPage)
        val inventory =
            Inventory(InventoryType.CHEST_6_ROW, Component.text("Barrel of Blocks ${page + 1}/${lastPage + 1}", NamedTextColor.DARK_AQUA))
        nonOreBlocks.drop(page * BLOCKS_PER_PAGE).take(BLOCKS_PER_PAGE).forEachIndexed { slot, material ->
            inventory.setItemStack(slot, ItemStack.of(material))
        }
        if (page > 0) inventory.setItemStack(45, item(Material.ARROW, "Previous page", NamedTextColor.AQUA))
        inventory.setItemStack(49, item(Material.BARRIER, "Close", NamedTextColor.RED))
        if (page < lastPage) inventory.setItemStack(53, item(Material.ARROW, "Next page", NamedTextColor.AQUA))
        session.screen = ShopScreen.BLOCKS
        session.inventory = inventory
        session.page = page
        player.openInventory(inventory)
    }

    private fun handleBlockClick(
        player: Player,
        session: ShopSession,
        slot: Int,
    ) {
        when (slot) {
            45 -> {
                openBlocks(player, session, session.page - 1)
            }

            49 -> {
                player.closeInventory()
            }

            53 -> {
                openBlocks(player, session, session.page + 1)
            }

            in 0 until BLOCKS_PER_PAGE -> {
                val material = nonOreBlocks.getOrNull(session.page * BLOCKS_PER_PAGE + slot) ?: return
                placeBlockBarrel(player, session, material)
            }
        }
    }

    private fun placeBlockBarrel(
        player: Player,
        session: ShopSession,
        material: Material,
    ) {
        val instance = player.instance ?: return
        val position = player.position.asBlockVec()
        if (!instance.getBlock(position).air()) {
            player.sendMessage(Component.text("Move so there is empty space at your feet to place the barrel.", NamedTextColor.RED))
            return
        }

        val contents = StorageContents()
        val stack = ItemStack.of(material, material.maxStackSize())
        for (slot in 0 until contents.inventory.size) {
            contents.inventory.setItemStack(slot, stack)
        }

        val transaction = purchase(player.uuid, "block-barrel:${material.key().value()}", BLOCK_BARREL_COST)
        if (transaction == null) {
            player.sendMessage(Component.text("You need $BLOCK_BARREL_COST gems for a barrel of blocks.", NamedTextColor.RED))
            return
        }

        var placed = false
        try {
            // Run the same protection listeners as a normal player placement, without consuming a held item.
            val placement = PlayerBlockPlaceEvent(player, instance, Block.BARREL, BlockFace.TOP, position, Vec.ZERO, PlayerHand.MAIN)
            placement.consumeBlock(false)
            EventDispatcher.call(placement)
            if (placement.isCancelled || !placement.block.compare(Block.BARREL)) {
                player.sendMessage(Component.text("You cannot place a barrel here.", NamedTextColor.RED))
                return
            }
            // A placement listener may have changed the destination while checking the event.
            if (player.instance !== instance || !instance.getBlock(position).air()) return
            instance.setBlock(position, Storage.withContents(placement.block, contents), placement.shouldDoBlockUpdates())
            Storage.register(Storage.keyFor(instance, position), contents)
            placed = true
        } finally {
            if (!placed) {
                check(refund(player.uuid, BLOCK_BARREL_COST)) { "Could not refund denied barrel purchase $transaction" }
            }
        }
        sessions.remove(player.uuid, session)
        player.closeInventory()
        player.sendMessage(
            Component.text("Placed a barrel full of ${material.key().value()}. Transaction ID: $transaction", NamedTextColor.GREEN),
        )
    }

    private fun item(
        material: Material,
        name: String,
        color: NamedTextColor,
        vararg lore: String,
    ): ItemStack =
        ItemStack
            .of(material)
            .with(
                DataComponents.CUSTOM_NAME,
                Component.text(name, color),
            ).with(
                DataComponents.LORE,
                lore.map { Component.text(it, NamedTextColor.GRAY) },
            )

    private val nonOreBlocks: List<Material> by lazy {
        Material
            .values()
            .filter { it.block() != null }
            .filter(::isSurvivalObtainableBlock)
            .sortedBy { it.key().asString() }
    }

    private fun isSurvivalObtainableBlock(material: Material): Boolean {
        val path = material.key().value()
        return path !in unobtainableBlockPaths && !isOreMaterial(path)
    }

    /** Excludes mined ores, raw-ore blocks, and compact blocks made from their drops. */
    private fun isOreMaterial(key: String): Boolean =
        key == "ancient_debris" ||
            key.startsWith("raw_") ||
            key in oreResourceBlockPaths ||
            key in copperBlockPaths ||
            Regex("(^|_)ore(s)?($|_)").containsMatchIn(key)

    private val oreResourceBlockPaths =
        setOf(
            "coal_block",
            "copper_block",
            "diamond_block",
            "emerald_block",
            "gold_block",
            "iron_block",
            "lapis_block",
            "netherite_block",
            "quartz_block",
            "redstone_block",
        )

    // Copper storage blocks have oxidation and waxed variants, all of which are excluded.
    private val copperBlockPaths =
        setOf(
            "copper_block",
            "exposed_copper",
            "oxidized_copper",
            "waxed_copper_block",
            "waxed_exposed_copper",
            "waxed_oxidized_copper",
            "waxed_weathered_copper",
            "weathered_copper",
        )

    /** Blocks with no survival-obtainable item form, plus Ender Chests by shop policy. */
    private val unobtainableBlockPaths =
        setOf(
            "air",
            "barrier",
            "bedrock",
            "budding_amethyst",
            "chain_command_block",
            "chorus_plant",
            "command_block",
            "dirt_path",
            "end_portal_frame",
            "ender_chest",
            "farmland",
            "infested_chiseled_stone_bricks",
            "infested_cobblestone",
            "infested_cracked_stone_bricks",
            "infested_deepslate",
            "infested_mossy_stone_bricks",
            "infested_stone",
            "infested_stone_bricks",
            "jigsaw",
            "large_fern",
            "light",
            "petrified_oak_slab",
            "repeating_command_block",
            "reinforced_deepslate",
            "spawner",
            "structure_block",
            "structure_void",
            "suspicious_gravel",
            "suspicious_sand",
            "tall_grass",
            "test_block",
            "test_instance_block",
            "trial_spawner",
            "vault",
        )
}

private class ShopSession(
    var screen: ShopScreen,
    var inventory: Inventory? = null,
    var token: String = UUID.randomUUID().toString(),
    var amount: Int = 0,
    var page: Int = 0,
    var boostType: BoostType? = null,
)

private enum class ShopScreen { MAIN, BOOST_SELECT, BOOST_CONFIRM, BLOCKS }

private enum class BoostType(
    val label: String,
    val command: String,
    val range: IntRange,
) {
    MINING("Mining boost", "boost", 2..5),
    HASTE("Haste", "haste", 1..2),
    ;

    fun price(multiplier: Int): Long =
        when (this) {
            MINING -> mapOf(2 to 500L, 3 to 1_000L, 4 to 1_250L, 5 to 1_500L).getValue(multiplier)
            HASTE -> mapOf(1 to 500L, 2 to 1_500L).getValue(multiplier)
        }
}

private fun boostSelectorDialog(
    token: String,
    type: BoostType,
): Dialog.Confirmation =
    Dialog.Confirmation(
        DialogMetadata(
            Component.text(type.label, NamedTextColor.GOLD),
            null,
            true,
            false,
            DialogAfterAction.CLOSE,
            emptyList(),
            listOf(
                DialogInput.SingleOption(
                    AMOUNT_KEY,
                    260,
                    type.range.map { multiplier ->
                        DialogInput.SingleOption.Option(
                            multiplier.toString(),
                            Component.text("${multiplier}x — ${type.price(multiplier)} gems", NamedTextColor.WHITE),
                            multiplier == type.range.first,
                        )
                    },
                    Component.text("One hour", NamedTextColor.GRAY),
                    true,
                ),
            ),
        ),
        DialogActionButton(
            Component.text("Continue", NamedTextColor.GREEN),
            null,
            120,
            DialogAction.DynamicCustom(BOOST_SELECT_ACTION, tokenPayload(token)),
        ),
        DialogActionButton(
            Component.text("Cancel", NamedTextColor.RED),
            null,
            120,
            DialogAction.DynamicCustom(CANCEL_ACTION, tokenPayload(token)),
        ),
    )

private fun confirmDialog(
    token: String,
    product: String,
    cost: Long,
): Dialog.Confirmation =
    Dialog.Confirmation(
        DialogMetadata(
            Component.text("Confirm purchase", NamedTextColor.GOLD),
            null,
            true,
            false,
            DialogAfterAction.CLOSE,
            listOf(DialogBody.PlainMessage(Component.text("$product will cost $cost gems.", NamedTextColor.WHITE), 260)),
            emptyList(),
        ),
        DialogActionButton(
            Component.text("Confirm", NamedTextColor.GREEN),
            null,
            120,
            DialogAction.DynamicCustom(BOOST_CONFIRM_ACTION, tokenPayload(token)),
        ),
        DialogActionButton(
            Component.text("Cancel", NamedTextColor.RED),
            null,
            120,
            DialogAction.DynamicCustom(CANCEL_ACTION, tokenPayload(token)),
        ),
    )

private fun tokenPayload(token: String): CompoundBinaryTag = CompoundBinaryTag.builder().putString(TOKEN_KEY, token).build()

private class GemCommand(
    private val repository: GemRepository,
) : Command("gem", "gems.admin") {
    init {
        val action =
            net.minestom.server.command.builder.arguments.ArgumentType
                .Word("action")
                .from("give", "take")
        val transactionsAction =
            net.minestom.server.command.builder.arguments.ArgumentType
                .Literal("transactions")
        val player =
            net.minestom.server.command.builder.arguments.ArgumentType
                .Word("player")
        val amount =
            net.minestom.server.command.builder.arguments.ArgumentType
                .Long("amount")
                .min(1)
        player.setSuggestionCallback { _, _, suggestion ->
            repository.playersMatching(suggestion.input.substringAfterLast(' ')).forEach {
                suggestion.addEntry(
                    net.minestom.server.command.builder.suggestion
                        .SuggestionEntry(it.name),
                )
            }
        }
        setSenderDefaultExecutor { sender, _ ->
            sender.sendMessage(
                Component.text(
                    "Usage: /gem transactions <player> | /gem <give|take> <player> <amount>",
                    NamedTextColor.LIGHT_PURPLE,
                ),
            )
        }
        addSenderSyntax("gems.admin", { sender, context ->
            val target = Economy.resolvePlayer(context[player])
            if (target == null) {
                sender.sendMessage(unknownPlayer(context[player]))
                return@addSenderSyntax
            }
            val transactions = repository.transactions(target.uuid)
            if (transactions.isEmpty()) {
                sender.sendMessage(Component.text("${target.name} has no gem transactions.", NamedTextColor.YELLOW))
                return@addSenderSyntax
            }
            sender.sendMessage(Component.text("Latest gem transactions for ${target.name}:", NamedTextColor.GOLD))
            transactions.forEach { transaction ->
                val timestamp = transactionTimeFormat.format(Instant.ofEpochMilli(transaction.createdAt))
                sender.sendMessage(
                    Component.text(
                        "$timestamp | ${transaction.product} | ${transaction.amount} gems | ${transaction.id}",
                        NamedTextColor.GRAY,
                    ),
                )
            }
        }, transactionsAction, player)
        addSenderSyntax("gems.admin", { sender, context ->
            val target = Economy.resolvePlayer(context[player])
            if (target == null) {
                sender.sendMessage(unknownPlayer(context[player]))
                return@addSenderSyntax
            }
            val delta = if (context[action] == "give") context[amount] else -context[amount]
            // A purchase can arrive before the buyer's first join.
            if (delta > 0) repository.ensureAccount(target.uuid)
            val balance = Economy.adjust(sender, target.uuid, delta, "admin ${context[action]}")
            if (balance == null) {
                sender.sendMessage(Component.text("${target.name} does not have enough gems.", NamedTextColor.RED))
                return@addSenderSyntax
            }
            sender.sendMessage(
                Component.text(
                    "${if (delta > 0) "Gave" else "Took"} ${kotlin.math.abs(
                        delta,
                    )} gems ${if (delta > 0) "to" else "from"} ${target.name}. Balance: $balance",
                    NamedTextColor.GREEN,
                ),
            )
        }, action, player, amount)
    }
}

private fun unknownPlayer(query: String): Component =
    Component.text("Unknown player '$query'. For someone who has never joined, use their UUID.", NamedTextColor.RED)

private class GemShopCommand : Command("gemshop") {
    init {
        setDefaultExecutor { player, _ -> Economy.openShop(player) }
    }
}
