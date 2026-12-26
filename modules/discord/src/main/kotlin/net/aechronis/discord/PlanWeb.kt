package net.aechronis.discord

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import net.aechronis.nodes.season.PlanProblem
import net.aechronis.nodes.season.PlannedPlayer
import net.aechronis.nodes.season.PlannedTown
import net.aechronis.nodes.season.TownPlan
import net.aechronis.nodes.season.TownPlanCheck
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.GZIPOutputStream

/** What the town planner page (map/planner.html) talks to, below `/paste/plan/<token>/`. */
internal class PlanWeb(
    private val plans: TownPlans,
) {
    /** The season's world.json, compressed once for everyone. */
    private class World(
        val source: Any,
        val id: String,
        val gzip: ByteArray,
    )

    private var world: World? = null

    fun register(server: HttpServer) {
        server.createContext(ROOT, ::handle)
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            try {
                // <token>/<action>, or world/<id>, which stays the same for every link.
                val parts =
                    exchange.requestURI.path
                        .removePrefix(ROOT)
                        .split('/')
                if (parts.size != 2) return error(exchange, 404, "Not found.")
                val (token, action) = parts
                if (token == "world") return sendWorld(exchange, action)
                val link = plans.link(token) ?: return error(exchange, 410, "expired")
                when {
                    action == "state" && exchange.requestMethod == "GET" -> state(exchange, link)
                    action !in setOf("save", "submit") || exchange.requestMethod != "POST" -> error(exchange, 404, "Not found.")
                    link.readOnly -> error(exchange, 403, "This link is read-only.")
                    else -> save(exchange, link, submit = action == "submit")
                }
            } catch (error: Exception) {
                System.err.println("[Discord] Town planner request failed (${error.javaClass.simpleName})")
                runCatching { error(exchange, 500, "The server had a problem. Try again shortly.") }
            }
        }
    }

    private fun state(
        exchange: HttpExchange,
        link: PlanLink,
    ) {
        val season = plans.season ?: return error(exchange, 503, NOT_READY)
        val plan = plans.store.plan(link.nation) ?: return error(exchange, 410, "expired")
        val shown = plan.submission?.plan?.takeIf { link.readOnly } ?: plan.draft
        val file = world() ?: return error(exchange, 503, NOT_READY)
        val mode =
            when {
                link.readOnly -> "readonly"
                plan.created -> "names"
                else -> "edit"
            }
        val body =
            buildJsonObject {
                put("nation", link.nation)
                put("mode", mode)
                put("expires", Instant.ofEpochMilli(link.expires).toString())
                put("worldUrl", "${ROOT}world/${file.id}")
                put("nodes", ids(plan.nodes))
                putJsonArray("otherNations") {
                    season.nations.values.filter { it.name != link.nation }.forEach { nation ->
                        addJsonObject {
                            put("name", nation.name)
                            nation.color?.let { put("color", ids(listOf(it.r, it.g, it.b))) }
                            put("nodes", ids(nation.nodes))
                        }
                    }
                }
                put("towns", towns(shown))
                put("approvedTowns", plan.approved?.takeIf { link.readOnly }?.let(::towns) ?: JsonNull)
                put("problems", problems(shown, plans.store.problems(link.nation, shown, season), emptySet()))
            }
        json(exchange, 200, body)
    }

    private fun save(
        exchange: HttpExchange,
        link: PlanLink,
        submit: Boolean,
    ) {
        val season = plans.season ?: return error(exchange, 503, NOT_READY)
        val body = exchange.requestBody.readNBytes(MAX_BODY + 1)
        if (body.size > MAX_BODY) return error(exchange, 413, "The plan is too large.")
        val typed = runCatching { readTowns(String(body, Charsets.UTF_8)) }.getOrNull()
        if (typed == null) return error(exchange, 400, "The server can’t read this plan. Reload the page and try again.")
        if (typed.size > MAX_TOWNS) return error(exchange, 400, "A plan can have at most $MAX_TOWNS towns.")
        val (towns, unchecked) = runBlocking { plans.findPlayers(link.nation, typed) }
        // Looking up names takes a while, and the nation may have a new leader by now.
        if (plans.link(link.token) == null) return error(exchange, 410, "expired")
        // A page opened before the towns were created still lets the leader move nodes, which would get lost here.
        if (plans.store.plan(link.nation)?.created == true && !madeForNames(body)) {
            return error(
                exchange,
                409,
                "The towns now exist in-game, so only leaders and helpers can change. Reload the page.",
            )
        }
        plans.store.saveDraft(link.nation, towns)
        val draft = plans.store.plan(link.nation)?.draft ?: return error(exchange, 410, "expired")
        val answer =
            if (submit) {
                val problems = plans.submit(link, season)
                buildJsonObject {
                    put("submitted", problems.isEmpty())
                    // Only leaders or helpers changed, so there is nothing for staff to review.
                    if (problems.isEmpty() && plans.store.plan(link.nation)?.waiting == null) put("applied", true)
                    if (problems.isNotEmpty()) put("problems", problems(draft, problems, unchecked))
                }
            } else {
                buildJsonObject { put("problems", problems(draft, plans.store.problems(link.nation, draft, season), unchecked)) }
            }
        json(exchange, 200, answer)
    }

    private fun madeForNames(body: ByteArray) =
        Json
            .parseToJsonElement(String(body, Charsets.UTF_8))
            .jsonObject["mode"]
            ?.jsonPrimitive
            ?.contentOrNull == "names"

    private fun readTowns(body: String): List<PlannedTown> {
        fun text(
            town: JsonObject,
            key: String,
        ) = town[key]
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            .orEmpty()
            .take(64)

        fun player(name: String) = if (name.isEmpty()) null else PlannedPlayer(name)
        return Json.parseToJsonElement(body).jsonObject.getValue("towns").jsonArray.map { element ->
            val town = element.jsonObject
            PlannedTown(
                name = text(town, "name"),
                home = town["home"]?.takeIf { it != JsonNull }?.jsonPrimitive?.int,
                nodes = town.getValue("nodes").jsonArray.mapTo(linkedSetOf()) { it.jsonPrimitive.int },
                leader = player(text(town, "leader")),
                helper = player(text(town, "helper")),
                capital = town["capital"]?.jsonPrimitive?.boolean == true,
            )
        }
    }

    private fun towns(plan: TownPlan) =
        JsonArray(
            plan.towns.map { town ->
                buildJsonObject {
                    put("name", town.name)
                    put("home", town.home)
                    put("nodes", ids(town.nodes))
                    put("leader", town.leader?.name)
                    put("helper", town.helper?.name)
                    put("capital", town.capital)
                }
            },
        )

    private fun problems(
        plan: TownPlan,
        problems: List<PlanProblem>,
        /** Names Mojang gave no answer for, which is not the same as an unknown name. */
        unchecked: Set<String>,
    ) = JsonArray(
        problems.map { problem ->
            val town = problem.town?.let(plan.towns::get)
            val named = town?.name?.ifBlank { null }
            var message = problem.message
            // The page puts the town's name in front by itself.
            if (named != null) message = message.removePrefix("${TownPlanCheck.label(plan, problem.town!!)}: ")
            if (problem.code == "player-unknown" && unchecked.any { message.endsWith(" for $it.") }) {
                message = "Minecraft’s name service isn’t answering, so not every name could be checked. Try again shortly."
            }
            buildJsonObject {
                put("code", problem.code)
                put("level", if (problem.blocking) "block" else "warn")
                put("town", named)
                put("message", message.replaceFirstChar(Char::uppercase))
            }
        },
    )

    private fun ids(values: Collection<Int>) = JsonArray(values.map(::JsonPrimitive))

    @Synchronized
    private fun world(): World? {
        val path = plans.folder.resolve("world.json")
        val source = runCatching { Files.getLastModifiedTime(path) to Files.size(path) }.getOrNull() ?: return null
        world?.takeIf { it.source == source }?.let { return it }
        val bytes = Files.readAllBytes(path)
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val gzip = ByteArrayOutputStream()
        GZIPOutputStream(gzip).use { it.write(bytes) }
        return World(source, id, gzip.toByteArray()).also { world = it }
    }

    /** Nobody can guess the id without having the file, so a season's map stays private until a link shows it. */
    private fun sendWorld(
        exchange: HttpExchange,
        id: String,
    ) {
        val file = world()?.takeIf { it.id == id && exchange.requestMethod == "GET" } ?: return error(exchange, 404, "Not found.")
        exchange.responseHeaders.set("Content-Encoding", "gzip")
        exchange.responseHeaders.set("Cache-Control", "private, max-age=86400, immutable")
        send(exchange, 200, file.gzip)
    }

    private fun error(
        exchange: HttpExchange,
        status: Int,
        message: String,
    ) = json(exchange, status, buildJsonObject { put("error", message) })

    private fun json(
        exchange: HttpExchange,
        status: Int,
        body: JsonObject,
    ) {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        send(exchange, status, body.toString().toByteArray())
    }

    private fun send(
        exchange: HttpExchange,
        status: Int,
        body: ByteArray,
    ) {
        exchange.responseHeaders.apply {
            set("Content-Type", "application/json")
            set("Referrer-Policy", "no-referrer")
            set("X-Content-Type-Options", "nosniff")
        }
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.write(body)
    }

    private companion object {
        const val ROOT = "/paste/plan/"
        const val NOT_READY = "The new season’s map isn’t ready yet. Please try again later."

        /** The largest nation needs about 20 KB. */
        const val MAX_BODY = 256 * 1024

        /** Rule 6.5(c) allows five; a draft may briefly have more. */
        const val MAX_TOWNS = 20
    }
}
