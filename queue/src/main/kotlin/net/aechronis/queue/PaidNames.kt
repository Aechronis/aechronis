package net.aechronis.queue

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Whether a paid account owns a name, asked of Mojang. */
class PaidNames(
    private val status: (String) -> Int? = ::askMojang,
) {
    private class Answer(
        val paid: Boolean,
        val until: Long,
    )

    private val answers = ConcurrentHashMap<String, Answer>()

    /** Null if Mojang can't tell, which must never be read as "free". Blocking. */
    fun isPaid(
        name: String,
        now: Long,
    ): Boolean? {
        val key = name.lowercase()
        answers[key]?.takeIf { it.until > now }?.let { return it.paid }
        val paid =
            when (status(name)) {
                200 -> true
                204, 404 -> false
                // An old "paid" answer is safe to reuse, an old "free" one is not.
                else -> return if (answers[key]?.paid == true) true else null
            }
        // Anyone can send any name, so the cache is capped.
        if (answers.size >= MAX_ANSWERS) {
            answers.values.removeIf { it.until <= now }
            if (answers.size >= MAX_ANSWERS) answers.clear()
        }
        answers[key] = Answer(paid, now + if (paid) PAID_MILLIS else FREE_MILLIS)
        return paid
    }

    private companion object {
        const val MAX_ANSWERS = 10_000
        const val PAID_MILLIS = 86_400_000L
        const val FREE_MILLIS = 300_000L
    }
}

private val HOSTS =
    listOf(
        "https://api.mojang.com/users/profiles/minecraft/",
        "https://api.minecraftservices.com/minecraft/profile/lookup/name/",
    )

private val http by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build() }

// Either address sometimes refuses with "too many requests" while the other still answers.
private fun askMojang(name: String): Int? =
    HOSTS.firstNotNullOfOrNull { host ->
        runCatching {
            val request = HttpRequest.newBuilder(URI(host + name)).timeout(Duration.ofSeconds(4)).build()
            http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }.getOrNull()?.takeIf { it == 200 || it == 204 || it == 404 }
    }
