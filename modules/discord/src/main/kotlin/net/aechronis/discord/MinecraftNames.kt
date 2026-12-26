package net.aechronis.discord

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/** Looks up Minecraft accounts by name at Mojang. */
internal class MinecraftNames(
    private val http: HttpClient,
) {
    data class Account(
        val uuid: UUID,
        val name: String,
    )

    private class Answer(
        val account: Account?,
        val expires: Long,
    )

    private val answers = ConcurrentHashMap<String, Answer>()

    /** Like [find], but may be ten minutes old. The planner asks for the same names on every save. */
    suspend fun findCached(name: String): Account? {
        val now = System.currentTimeMillis()
        val key = name.lowercase()
        answers[key]?.takeIf { it.expires > now }?.let { return it.account }
        val account = find(name)
        answers.values.removeIf { it.expires <= now }
        answers[key] = Answer(account, now + 10 * 60_000)
        return account
    }

    /** The account that holds [name] right now, or null if there is none. Throws if Mojang can't tell. */
    suspend fun find(name: String): Account? {
        if (!NAME.matches(name)) return null
        // Either address sometimes refuses with "too many requests" while the other still answers.
        val (status, body) =
            HOSTS.firstNotNullOfOrNull { host -> ask(host + name).takeIf { it.first in ANSWERS } } ?: error("no answer from Mojang")
        if (status != 200) return null
        val json = Json.parseToJsonElement(body).jsonObject
        val id = json.getValue("id").jsonPrimitive.content
        return Account(UUID.fromString(id.replaceFirst(UNDASHED, "$1-$2-$3-$4-$5")), json.getValue("name").jsonPrimitive.content)
    }

    /** Status and body; status 0 if the request failed. */
    private suspend fun ask(url: String): Pair<Int, String> =
        try {
            withTimeoutOrNull(4.seconds) {
                val reply = http.get(url)
                reply.status.value to reply.bodyAsText()
            }
        } catch (_: IOException) {
            null
        } ?: (0 to "")

    private companion object {
        val HOSTS =
            listOf(
                "https://api.mojang.com/users/profiles/minecraft/",
                "https://api.minecraftservices.com/minecraft/profile/lookup/name/",
            )

        /** Found, and the two ways to say there is no such account. */
        val ANSWERS = setOf(200, 204, 404)
        val NAME = Regex("[A-Za-z0-9_]{1,16}")
        val UNDASHED = Regex("(.{8})(.{4})(.{4})(.{4})(.{12})")
    }
}
