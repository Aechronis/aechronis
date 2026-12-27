package net.aechronis.server.io

import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.TagStringIO
import net.minestom.server.MinecraftServer
import net.minestom.server.component.DataComponents
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.SwingAnimation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The item data was written by Minestom 2026.10.07-26.2. */
class SavedItemsTest {
    init {
        if (MinecraftServer.process() == null) MinecraftServer.init()
    }

    private val gun =
        """{id:"minecraft:warped_fungus_on_a_stick",count:1,components:{"minecraft:swing_animation":{type:"none"},""" +
            """"minecraft:item_model":"aechronis:chassepot-equip","minecraft:custom_data":{"aechronis:name":"chassepot"},""" +
            """"minecraft:lore":[{italic:0b,color:"gray",text:"Ammo: ",extra:[{italic:0b,color:"gold",text:"Rifle Cartridge"}]}],""" +
            """"minecraft:tool":{damage_per_block:0,can_destroy_blocks_in_creative:0b,default_mining_speed:0.0f,""" +
            """rules:[{correct_for_drops:0b,speed:1.0E9f,blocks:"minecraft:sculk_vein"}]},"minecraft:damage":99,""" +
            """"minecraft:use_cooldown":{seconds:1.0f,cooldown_group:"aechronis:gun_use"}}}"""

    private val reader = TagStringIO.builder().acceptHeterogeneousLists(true).build()

    private fun nbt(snbt: String): CompoundBinaryTag = reader.asCompound(snbt)

    private fun decode(snbt: String): ItemStack {
        val item = SavedItems.decode(nbt(snbt))
        assertEquals(item, SavedItems.decode(item.toItemNBT(MinecraftServer.process())), "current format must pass through unchanged")
        return item
    }

    private fun name(item: ItemStack) = item.get(DataComponents.CUSTOM_DATA)?.nbt()?.getString("aechronis:name")

    private fun assertGun(item: ItemStack) {
        assertEquals(SwingAnimation(SwingAnimation.Type.NONE, 6), item.get(DataComponents.ATTACK_ANIMATION))
        assertEquals("chassepot", name(item))
        assertEquals("aechronis:chassepot-equip", item.get(DataComponents.ITEM_MODEL))
        assertEquals(99, item.get(DataComponents.DAMAGE))
        assertEquals(1, item.get(DataComponents.LORE)?.size)
        assertNotNull(item.get(DataComponents.TOOL))
        assertNotNull(item.get(DataComponents.USE_COOLDOWN))
    }

    @Test
    fun `gun keeps its components`() = assertGun(decode(gun))

    @Test
    fun `slot entry decodes`() = assertGun(SavedItems.decodeSlot(nbt(gun).putByte("Slot", 3)))

    @Test
    fun `throwable stays silent`() {
        val item =
            decode(
                """{id:"minecraft:snowball",count:1,components:{"minecraft:max_stack_size":1,""" +
                    """"minecraft:custom_data":{"aechronis:name":"dynamite"},"minecraft:consumable":{consume_seconds:3600.0f,""" +
                    """has_consume_particles:0b,sound:"minecraft:intentionally_empty",animation:"trident"}}}""",
            )
        val consumable = assertNotNull(item.get(DataComponents.CONSUMABLE))
        assertEquals(3600f, consumable.consumeSeconds())
        assertNull(consumable.sound())
        assertEquals("dynamite", name(item))
    }

    @Test
    fun `nested gun decodes and stacks over 99 keep their total`() {
        for (component in listOf("container", "bundle_contents")) {
            val dirt = """{id:"minecraft:dirt",count:250}"""
            val item =
                decode("""{id:"minecraft:chest",count:1,components:{"minecraft:$component":[{id:"minecraft:air",count:0},$gun,$dirt]}}""")
            val type = if (component == "container") DataComponents.CONTAINER else DataComponents.BUNDLE_CONTENTS
            val contents = assertNotNull(item.get(type))
            assertGun(contents.first())
            assertTrue(contents.drop(1).all { it.material() == Material.DIRT })
            assertEquals(250, contents.drop(1).sumOf { it.amount() })
        }
        val stick = decode("""{id:"minecraft:stick",count:1,components:{"minecraft:use_remainder":$gun}}""")
        assertGun(assertNotNull(stick.get(DataComponents.USE_REMAINDER)))
    }

    @Test
    fun `removal form and names without a namespace are renamed`() {
        for (key in listOf("!minecraft:swing_animation", "!swing_animation")) {
            val patch = decode("""{id:"minecraft:wooden_spear",count:1,components:{"$key":{}}}""")
            assertNull(patch.get(DataComponents.ATTACK_ANIMATION))
        }
        val animated = decode("""{id:"minecraft:stick",count:1,components:{swing_animation:{type:"stab",duration:9}}}""")
        assertEquals(SwingAnimation(SwingAnimation.Type.STAB, 9), animated.get(DataComponents.ATTACK_ANIMATION))
    }

    @Test
    fun `other changed components decode`() {
        val item =
            decode(
                """{id:"minecraft:decorated_pot",count:1,components:{"minecraft:map_color":66051,"!minecraft:map_color":{},""" +
                    """"minecraft:tooltip_display":{hidden_components:["minecraft:swing_animation","minecraft:map_color"]},""" +
                    """"minecraft:lore":["a",{text:"b"}],""" +
                    """"minecraft:pot_decorations":["minecraft:brick","minecraft:angler_pottery_sherd","minecraft:brick","minecraft:brick"]}}""",
            )
        assertEquals(setOf(DataComponents.ATTACK_ANIMATION), item.get(DataComponents.TOOLTIP_DISPLAY)?.hiddenComponents())
        assertEquals(2, item.get(DataComponents.LORE)?.size)
        val pot = assertNotNull(item.get(DataComponents.POT_DECORATIONS))
        assertEquals(Material.ANGLER_POTTERY_SHERD, pot.left()?.material())
        assertNull(pot.back())
    }

    @Test
    fun `custom data is never changed`() {
        val data = """{components:{"minecraft:swing_animation":1},sound:"minecraft:intentionally_empty",Items:[$gun]}"""
        val item = decode("""{id:"minecraft:stick",count:1,components:{"minecraft:custom_data":$data}}""")
        assertEquals(nbt(data), item.get(DataComponents.CUSTOM_DATA)?.nbt())
    }

    @Test
    fun `unknown data still throws`() {
        assertFailsWith<Exception> { SavedItems.decode(nbt("""{id:"minecraft:stick",count:1,components:{"minecraft:nope":1}}""")) }
        assertFailsWith<Exception> { SavedItems.decode(nbt("""{id:"minecraft:nope",count:1}""")) }
        assertFailsWith<Exception> { SavedItems.decode(CompoundBinaryTag.empty()) }
    }
}
