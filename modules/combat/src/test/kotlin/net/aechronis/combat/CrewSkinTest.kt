package net.aechronis.combat

import net.aechronis.combat.utils.GunHandSkins
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

class CrewSkinTest {
    @Test
    fun `each skin customization setting hides its own outer layer`() {
        val skin = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 64) for (x in 0 until 64) skin.setRGB(x, y, -1)
        val layers =
            mapOf(
                "jacket" to Triple(1, 20, 36),
                "left sleeve" to Triple(2, 52, 52),
                "right sleeve" to Triple(3, 44, 36),
                "left trouser leg" to Triple(4, 4, 52),
                "right trouser leg" to Triple(5, 4, 36),
            )
        for ((hidden, setting) in layers) {
            val crew = ImageIO.read(ByteArrayInputStream(GunHandSkins.crewArms(skin, false, 62 and (1 shl setting.first).inv())))
            for ((layer, place) in layers) {
                assertEquals(if (layer == hidden) 0 else -1, crew.getRGB(place.second, place.third), "$layer with the $hidden hidden")
            }
        }
    }
}
