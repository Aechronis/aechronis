package net.aechronis.queue

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Passwords of players without a paid account, one `lowercase-name=Name:salt:hash` line each.
 * The file is read on every call, so staff reset a password by deleting the player's line.
 */
class Accounts(
    private val file: Path,
) {
    private val random = SecureRandom()

    /** The name as first registered, or null if it isn't. */
    @Synchronized
    fun registeredName(name: String): String? = load().getProperty(name.lowercase())?.substringBefore(':')

    /** False if the name is already registered. */
    fun register(
        name: String,
        password: String,
    ): Boolean {
        val salt = ByteArray(16).also(random::nextBytes)
        val entry = "$name:${encode(salt)}:${encode(hash(password, salt))}"
        synchronized(this) {
            val accounts = load()
            if (accounts.putIfAbsent(name.lowercase(), entry) != null) return false
            save(accounts)
        }
        return true
    }

    fun check(
        name: String,
        password: String,
    ): Boolean {
        val entry = synchronized(this) { load().getProperty(name.lowercase()) } ?: return false
        val (_, salt, hash) = entry.split(':')
        return MessageDigest.isEqual(Base64.getDecoder().decode(hash), hash(password, Base64.getDecoder().decode(salt)))
    }

    private fun load(): Properties {
        val accounts = Properties()
        if (Files.exists(file)) Files.newBufferedReader(file).use(accounts::load)
        return accounts
    }

    private fun save(accounts: Properties) {
        val temporary = file.resolveSibling("${file.fileName}.tmp")
        Files.createDirectories(file.toAbsolutePath().parent)
        Files.newBufferedWriter(temporary).use { accounts.store(it, null) }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun hash(
        password: String,
        salt: ByteArray,
    ): ByteArray =
        SecretKeyFactory
            .getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, 210_000, 256))
            .encoded
}
