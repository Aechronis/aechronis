package net.aechronis.discord

import dev.kord.common.entity.Snowflake
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.aechronis.server.modules.AechronisModule
import net.aechronis.server.modules.ModuleCommands
import net.aechronis.server.modules.ModuleContext
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class DiscordModule : AechronisModule {
    override val id = "discord"
    override val dependencies = setOf("nodes", "luckperms", "economy", "worldedit", "punishments", "imagemaps", "whitelist")

    private var job: Job? = null

    override fun initialize(context: ModuleContext) {
        val token = System.getenv("DISCORD_BOT_TOKEN")?.trim().orEmpty()
        if (token.isEmpty()) {
            println("[Discord] Disabled: set DISCORD_BOT_TOKEN to enable the bot")
            return
        }
        val guild = System.getenv("DISCORD_GUILD_ID")?.trim()?.takeIf { it.isNotEmpty() }
        val guildId = guild?.toULongOrNull()?.takeIf { it > 0u }?.let(::Snowflake)
        if (guild != null && guildId == null) {
            System.err.println("[Discord] Disabled: DISCORD_GUILD_ID must be a positive Discord server ID")
            return
        }

        // Invalid storage disables the integration instead of silently discarding account links.
        val links = AccountLinks(Path.of("discord", "accounts.json"))
        ModuleCommands.register(DiscordAccountCommand(links))
        val commands = NodesCommands(links)
        val supervisor = SupervisorJob()
        job = supervisor
        val scope = CoroutineScope(supervisor + Dispatchers.IO + CoroutineName("discord"))
        val staffChannel =
            System
                .getenv("DISCORD_STAFF_REVIEW_CHANNEL_ID")
                ?.trim()
                ?.toULongOrNull()
                ?.takeIf { it > 0u }
                ?.let(::Snowflake)
        // Public base of the web chunk picker and the town planner, e.g. https://map.aechronis.net/paste/ proxied to the local port.
        val webUrl =
            System
                .getenv("DISCORD_PASTE_WEB_URL")
                ?.trim()
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?.let { if (it.endsWith("/")) it else "$it/" }
        val webPort =
            System
                .getenv("DISCORD_PASTE_WEB_PORT")
                ?.trim()
                ?.toIntOrNull()
                ?.takeIf { it in 1..65535 } ?: 8766
        val pastes =
            if (staffChannel == null) {
                println("[Discord] /paste disabled: set DISCORD_STAFF_REVIEW_CHANNEL_ID")
                null
            } else if (webUrl == null) {
                println("[Discord] /paste disabled: set DISCORD_PASTE_WEB_URL to the public address of the chunk picker")
                null
            } else {
                PasteOrders(links, context.instance, staffChannel, webUrl)
            }
        val punishmentLog =
            System
                .getenv("DISCORD_PUNISHMENT_LOG_CHANNEL_ID")
                ?.trim()
                ?.toULongOrNull()
                ?.takeIf { it > 0u }
                ?.let(::Snowflake)
        if (punishmentLog == null) println("[Discord] Punishment log disabled: set DISCORD_PUNISHMENT_LOG_CHANNEL_ID")
        // Pinged when a punishment still needs a nuke or rollback.
        val adminRole =
            System
                .getenv("DISCORD_ADMIN_ROLE_ID")
                ?.trim()
                ?.toULongOrNull()
                ?.takeIf { it > 0u }
                ?.let(::Snowflake)
        // /schemupload only works in this channel; whoever can post there may upload.
        val schems =
            System
                .getenv("DISCORD_SCHEM_UPLOAD_CHANNEL_ID")
                ?.trim()
                ?.toULongOrNull()
                ?.takeIf { it > 0u }
                ?.let { SchemUpload(Snowflake(it)) }
        if (schems == null) println("[Discord] /schemupload disabled: set DISCORD_SCHEM_UPLOAD_CHANNEL_ID")
        // Roles for purchased ranks, e.g. supporter=123,supporter-plus=456,vip=789,legend=1011.
        val rankValue = System.getenv("DISCORD_RANK_ROLES")?.trim().orEmpty()
        val parsed = rankValue.takeIf { it.isNotEmpty() }?.let(RankRoles::parse)
        val rankRoles =
            if (guildId != null &&
                parsed != null
            ) {
                RankRoles(links, guildId, parsed, Path.of("discord", "rank-roles.txt"))
            } else {
                null
            }
        if (rankRoles == null) println("[Discord] Rank roles disabled: set DISCORD_GUILD_ID and DISCORD_RANK_ROLES=group=roleId,...")
        val nations = NationApplications.Settings.fromEnvironment(adminRole, webUrl)
        scope.launch {
            DiscordBot.run(
                token,
                guildId,
                scope,
                links,
                commands,
                pastes,
                punishmentLog,
                adminRole,
                schems,
                staffChannel,
                rankRoles,
                nations,
                webPort,
            )
        }
    }

    override fun prepareForShutdown(context: ModuleContext) = stop()

    override fun shutdown(context: ModuleContext) {
        stop()
        stopKtorNonceGenerator()
    }

    private fun stop() {
        val active = job ?: return
        // Cancel suspended tick reads before waiting, since reload may have paused gameplay.
        runBlocking {
            withTimeout(30_000) { active.cancelAndJoin() }
        }
        job = null
    }

    // Ktor never stops the static executor behind its nonce generator. Each module JAR has its own
    // copy, and its thread would keep this classloader, and every module it depends on, alive after
    // a reload or restart.
    private fun stopKtorNonceGenerator() {
        val field = Class.forName("io.ktor.util.NonceKt").getDeclaredField("nonceGeneratorDispatcher")
        field.isAccessible = true
        val executor = (field.get(null) as ExecutorCoroutineDispatcher).executor as ExecutorService
        executor.shutdownNow()
        check(executor.awaitTermination(15, TimeUnit.SECONDS)) { "Ktor nonce generator did not stop before unload" }
    }
}
