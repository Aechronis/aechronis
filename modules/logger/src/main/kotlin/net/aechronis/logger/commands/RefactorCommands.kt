package net.aechronis.logger.commands

import net.aechronis.logger.Logger
import net.aechronis.logger.params.LookupSuggestions
import net.aechronis.logger.params.ParamKey
import net.aechronis.logger.query.QueryParser
import net.aechronis.logger.rollback.PendingRollbackRegistry
import net.aechronis.logger.rollback.RollbackExecution
import net.aechronis.logger.rollback.RollbackOperationKind
import net.aechronis.logger.rollback.RollbackSafety
import net.aechronis.logger.rollback.showRollbackPreview
import net.aechronis.logger.storage.Tables
import net.aechronis.server.Server
import net.aechronis.server.hasPermission
import net.aechronis.server.modules.ModulePermissions
import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.entity.Player

/**
 * Every `a:` word of the rollbackable tables except clicks, which are never rolled back. Without `a:`,
 * explosions and regen stay out: they heal on their own.
 */
private val ROLLBACK_ACTIONS = Tables.block.actions.keys - "click" + Tables.container.actions.keys
private val DEFAULT_ACTIONS = setOf("block", "container")
private val ROLLBACK_FLAGS = listOf("#preview", "#force", "#global")

const val MUTATION_USAGE =
    "Usage: /logger <rollback|restore> u:<user> t:<time> r:<radius> a:<action> i:<include> e:<exclude> [#preview] [#force]"

open class LoggerMutationCommand(
    name: String,
    permission: String,
    alias: String,
    private val kind: RollbackOperationKind,
) : Command(name, permission, alias) {
    init {
        ModulePermissions.register("$permission.force", "$permission.confirm")
        setDefaultExecutor { sender, _ -> sender.sendMessage(Component.text(MUTATION_USAGE, NamedTextColor.GOLD)) }
        val params =
            ArgumentType.StringArray("params").setSuggestionCallback { _, _, suggestion ->
                LookupSuggestions.suggest(suggestion, ROLLBACK_ACTIONS, ROLLBACK_FLAGS)
            }

        addSyntax({ sender: Player, context ->
            val tokens = context.get(params)
            if (tokens.size == 1 && tokens[0].startsWith("confirm:")) {
                confirm(sender, tokens[0].removePrefix("confirm:"))
                return@addSyntax
            }
            if (tokens.size == 1 && tokens[0].startsWith("cancel:")) {
                val cancelled = PendingRollbackRegistry.cancel(sender.uuid, tokens[0].removePrefix("cancel:"))
                sender.sendMessage(
                    Component.text(if (cancelled) "[Logger] operation cancelled" else "[Logger] nothing to cancel", NamedTextColor.GRAY),
                )
                return@addSyntax
            }
            plan(sender, tokens.toList())
        }, params)
    }

    private fun plan(
        sender: Player,
        tokens: List<String>,
    ) {
        val flags = tokens.filter { it.startsWith('#') }.map { it.lowercase() }.toSet()
        (flags - ROLLBACK_FLAGS.toSet()).firstOrNull()?.let {
            sender.sendMessage(Component.text("Unknown flag: $it", NamedTextColor.RED))
            return
        }
        if ("#force" in flags && !sender.hasPermission("$permission.force")) {
            sender.sendMessage(Component.text("You don't have permission to force operations", NamedTextColor.RED))
            return
        }
        val instance = sender.instance
        if (instance == null || instance.uuid != Server.primaryWorldInstanceId) {
            sender.sendMessage(Component.text("[Logger] this world is not logged", NamedTextColor.RED))
            return
        }
        val params = tokens.filterNot { it.startsWith('#') && it.lowercase() != "#global" }
        val scoped =
            "#global" in flags ||
                params.any { ParamKey.fromKey(it.substringBefore(':')) in setOf(ParamKey.RADIUS, ParamKey.CHUNK_RADIUS) }
        val position = sender.position
        val lookup =
            try {
                QueryParser.parse(
                    if (scoped) params else params + "r:${Logger.config.defaultRollbackRadius}",
                    position.blockX(),
                    position.blockY(),
                    position.blockZ(),
                )
            } catch (error: IllegalArgumentException) {
                sender.sendMessage(Component.text(error.message ?: "Invalid parameters", NamedTextColor.RED))
                sender.sendMessage(Component.text(MUTATION_USAGE, NamedTextColor.GRAY))
                return
            }
        val query = lookup.query
        query.actions.firstOrNull { it !in ROLLBACK_ACTIONS }?.let {
            sender.sendMessage(Component.text("[Logger] '$it' cannot be rolled back", NamedTextColor.RED))
            return
        }
        val targetTs = query.since
        if (targetTs == null) {
            sender.sendMessage(Component.text("t:<duration> is required", NamedTextColor.RED))
            return
        }
        if (query.area == null && query.users.isEmpty()) {
            sender.sendMessage(Component.text("[Logger] global operations require u:<user>", NamedTextColor.RED))
            return
        }
        sender.sendMessage(Component.text("[Logger] searching history...", NamedTextColor.GRAY))
        Logger.rollbackService
            .computePlanAsync(
                kind,
                query.copy(actions = query.actions.ifEmpty { DEFAULT_ACTIONS }),
                lookup.summary,
                targetTs,
                instance.uuid,
                safeMode = "#force" !in flags,
                maxPositions = if ("#force" in flags) null else Logger.config.rollbackMaxPositions,
            ).whenComplete { plan, failure ->
                when {
                    failure != null -> RollbackExecution.reportFailure(sender, "preview failed", failure)
                    plan.totalChangeCount == 0 -> sender.sendMessage(Component.text("[Logger] no matching changes", NamedTextColor.GRAY))
                    "#preview" in flags -> showRollbackPreview(sender, plan, null)
                    RollbackSafety.enabled(
                        sender.uuid,
                    ) -> showRollbackPreview(sender, plan, PendingRollbackRegistry.register(sender.uuid, plan))
                    else -> RollbackExecution.execute(sender, plan)
                }
            }
    }

    private fun confirm(
        sender: Player,
        token: String,
    ) {
        if (!sender.hasPermission("$permission.confirm")) {
            sender.sendMessage(Component.text("You don't have permission to confirm operations", NamedTextColor.RED))
            return
        }
        val plan = PendingRollbackRegistry.consume(sender.uuid, token)
        if (plan == null) {
            sender.sendMessage(Component.text("[Logger] confirmation expired or invalid", NamedTextColor.RED))
            return
        }
        RollbackExecution.execute(sender, plan)
    }
}

class Restore : LoggerMutationCommand("restore", "logger.restore", "rs", RollbackOperationKind.RESTORE)

class Rollback : LoggerMutationCommand("rollback", "logger.rollback", "rb", RollbackOperationKind.ROLLBACK)
