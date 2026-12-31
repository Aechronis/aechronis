package net.aechronis.combat.utils

import net.aechronis.server.modules.ModuleContext
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerSkin
import net.minestom.server.event.player.AsyncPlayerPreLoginEvent
import net.minestom.server.event.player.PlayerDisconnectEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** A texture-only pack for the local player's animated hands. All image and HTTP work runs off tick. */
object GunHandSkins {
    const val HAND_TEXTURE = "assets/aechronis/textures/item/hands.png"
    private const val CREW_ARMS_TEXTURE = "assets/aechronis/textures/item/crew-arms.png"

    /** Set by an iteration during configure when its vehicles show the operator's own arms. */
    @Volatile var crewArms = false

    @Volatile private var template: ByteArray? = null

    @Volatile private var decoded: Pair<ByteArray, BufferedImage>? = null
    private const val RETRY_MILLIS = 30_000L
    private val packMetadata =
        """{"pack":{"description":"§6§lAechronis\n§7Gun hands","min_format":[75,0],"max_format":[104,0]}}"""
            .toByteArray()

    private class SkinRequest(
        val skin: PlayerSkin?,
        val layers: Int,
    ) {
        @Volatile var retryAfter = Long.MAX_VALUE
    }

    private val requests = ConcurrentHashMap<Player, SkinRequest>()

    // Player.skin is only set after configuration and Player hides its login profile, so the
    // textures are captured at pre-login for the configuration-phase pack build.
    // ponytail: a login rejected after pre-login leaves one small entry until that player rejoins.
    private val loginSkins = ConcurrentHashMap<UUID, PlayerSkin>()

    // Where each column of a wide arm's texture is found on a slim arm, whose front, back and ends are 3 pixels wide.
    private val SLIM_SIDE_COLUMNS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 13)
    private val SLIM_END_COLUMNS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 6, 7, 8, 9, 9, 12, 13, 14, 15)

    /** The Skin Customization bit, left, top and width of the outer layer of the body, each leg and each arm. */
    private val OUTER_LAYERS =
        listOf(listOf(2, 16, 32, 24), listOf(32, 0, 32, 16), listOf(16, 0, 48, 16), listOf(8, 40, 32, 16), listOf(4, 48, 48, 16))
    private const val SHOWN_LAYERS = 62
    private const val SLEEVES = 12

    @Volatile private var context: ModuleContext? = null
    private var registration: AutoCloseable? = null

    /** The active iteration registers its own atlas during configure, before combat starts. */
    fun registerTemplate(readTemplate: () -> ByteArray) {
        check(template == null) { "A gun hand atlas is already registered" }
        // Retain bytes, never a callback into an iteration's retiring classloader.
        replaceTemplate(readTemplate())
    }

    fun replaceTemplate(bytes: ByteArray) {
        if (template?.contentEquals(bytes) == true) return
        template = bytes.copyOf()
        requests.values.forEach { it.retryAfter = 0L }
    }

    fun initialize(context: ModuleContext) {
        check(this.context == null) { "Gun hand skins are already initialized" }
        this.context = context
        registration = context.registerPlayerResourcePack("gun-hands", ::pack)
        // The configuration-phase request seeds the skin from the login profile; this
        // spawn check only refreshes when Player.skin or the sleeves really differ.
        context.addListener(PlayerSpawnEvent::class.java) { update(it.player) }
        context.addListener(AsyncPlayerPreLoginEvent::class.java) { event ->
            val textures = event.gameProfile.properties.firstOrNull { it.name == "textures" }
            if (textures == null) {
                loginSkins.remove(event.playerUuid)
            } else {
                loginSkins[event.playerUuid] = PlayerSkin(textures.value, textures.signature)
            }
        }
        context.addListener(PlayerDisconnectEvent::class.java) {
            requests.remove(it.player)
            loginSkins.remove(it.player.uuid)
        }
    }

    /** Cheap identity/state check; only a changed skin or a failed download schedules work. */
    fun update(player: Player) {
        val context = context ?: return
        if (player.instance == null) return
        val skin = player.skin
        val layers = shownLayers(player)
        var changed = false
        requests.compute(player) { _, previous ->
            if (previous == null ||
                previous.skin != skin ||
                previous.layers != layers ||
                System.currentTimeMillis() >= previous.retryAfter
            ) {
                changed = true
                SkinRequest(skin, layers)
            } else {
                previous
            }
        }
        if (changed) context.refreshPlayerResourcePacks(player)
    }

    /** Without crew arms only the sleeves are ever seen, so changing anything else must not reload the pack. */
    private fun shownLayers(player: Player): Int {
        val shown = player.settings.displayedSkinParts().toInt() and SHOWN_LAYERS
        return if (crewArms) shown else shown or SLEEVES.inv() and SHOWN_LAYERS
    }

    private fun pack(player: Player): Map<String, ByteArray>? {
        if (context == null) return null
        val template = template
        if (template == null && !crewArms) return null
        // Building during configuration ships the hands with the base stack. Pushing them
        // after spawn would force a second full client reload while chunks stream in.
        val request =
            requests.computeIfAbsent(player) {
                SkinRequest(
                    it.skin ?: loginSkins.remove(it.uuid),
                    shownLayers(it),
                )
            }
        // A disconnect may have cleared the map just before this worker re-seeded it.
        if (!player.isOnline) {
            requests.remove(player, request)
            return null
        }
        var prepared = false
        try {
            val resolved = GunSkinTexture.resolve(player.uuid, request.skin) ?: return null
            val assets =
                buildMap {
                    put("pack.mcmeta", packMetadata)
                    if (template != null) {
                        put(HAND_TEXTURE, personalize(template, resolved.image, resolved.slim, request.layers))
                    }
                    if (crewArms) put(CREW_ARMS_TEXTURE, crewArms(resolved.image, resolved.slim, request.layers))
                }
            if (requests[player] !== request) return null
            prepared = true
            return assets
        } finally {
            if (!prepared && requests[player] === request) {
                request.retryAfter = System.currentTimeMillis() + RETRY_MILLIS
            }
        }
    }

    internal fun personalize(
        template: ByteArray,
        skin: BufferedImage,
        slim: Boolean,
        layers: Int = SHOWN_LAYERS,
    ): ByteArray {
        val atlas = decodedAtlas(template)
        require(skin.width == 64 && skin.height == 64) { "Gun hand skin must be normalized to 64x64" }
        val pixels = visibleSkin(skin, layers)
        atlas.setRGB(256, 16, 64, 64, pixels, 0, 64)
        atlas.setRGB(257, 0, if (slim) 0xff010000.toInt() else 0xff000000.toInt())
        atlas.setRGB(258, 0, 0xff010000.toInt())
        return png(atlas)
    }

    /** Skin Customization settings also apply to the replacement first-person arms and body. */
    private fun visibleSkin(
        skin: BufferedImage,
        layers: Int,
    ): IntArray {
        val pixels = skin.getRGB(0, 0, 64, 64, null, 0, 64)
        for ((bit, x, y, width) in OUTER_LAYERS) {
            if (layers and bit != 0) continue
            for (row in y until y + 16) pixels.fill(0, row * 64 + x, row * 64 + x + width)
        }
        return pixels
    }

    /** The skin for the crew arm and body models. The arms are always wide: a slim arm's faces are widened to fit. */
    internal fun crewArms(
        skin: BufferedImage,
        slim: Boolean,
        layers: Int = SHOWN_LAYERS,
    ): ByteArray {
        val pixels = visibleSkin(skin, layers)
        val crew = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        crew.setRGB(0, 16, 64, 48, pixels, 16 * 64, 64)
        for ((left, top) in listOf(40 to 16, 40 to 32, 32 to 48, 48 to 48)) {
            for (y in 0 until 16) {
                for (x in 0 until 16) {
                    val source = if (slim) (if (y < 4) SLIM_END_COLUMNS else SLIM_SIDE_COLUMNS)[x] else x
                    crew.setRGB(left + x, top + y, pixels[(top + y) * 64 + left + source])
                }
            }
        }
        return png(crew)
    }

    private fun png(image: BufferedImage): ByteArray =
        ByteArrayOutputStream().use { output ->
            check(ImageIO.write(image, "png", output)) { "PNG writer is unavailable" }
            output.toByteArray()
        }

    // Every player's hands start from the same atlas, so it is decoded once per template and
    // each build paints into a copy of its pixels.
    private fun decodedAtlas(template: ByteArray): BufferedImage {
        val atlas =
            decoded?.takeIf { it.first === template }?.second
                ?: checkNotNull(ImageIO.read(ByteArrayInputStream(template))) { "Missing gun animation atlas" }.also { atlas ->
                    require(
                        atlas.width == 1024 && atlas.height >= 512 && atlas.height.countOneBits() == 1,
                    ) { "Unexpected gun animation atlas dimensions" }
                    require(atlas.getRGB(256, 0) == 0xff534b49.toInt()) { "Gun animation atlas has no skin layout marker" }
                    decoded = template to atlas
                }
        return BufferedImage(atlas.colorModel, atlas.copyData(null), atlas.isAlphaPremultiplied, null)
    }

    fun shutdown() {
        context = null
        template = null
        crewArms = false
        decoded = null
        registration?.close()
        registration = null
        requests.clear()
        loginSkins.clear()
    }
}
