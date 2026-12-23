package me.hyperpods.bridge.protocol

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class WidgetRealManifestTest {
    /** Synthetic four-cell manifests; the phone cell stays stock. */
    @Test fun syntheticManifestsRemainValidXmlAndUpgradeToCurrentRules() {
        for (name in listOf("wb_40155", "wb_40154", "wb_20153")) {
            val original = javaClass.getResourceAsStream("/widget/$name.xml")!!.bufferedReader().use { it.readText() }
            val patched = WidgetPatchSpec.patchManifest(original)
            assertNotNull("$name: ${WidgetPatchSpec.lastFailedAnchor}", patched)
            assertTrue(WidgetPatchSpec.chargeLayoutCurrent(patched!!))
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(patched.toByteArray()))
            val images = document.getElementsByTagName("Image")
            val originalImages = factory.newDocumentBuilder().parse(ByteArrayInputStream(original.toByteArray()))
                .getElementsByTagName("Image")
            val variables = document.getElementsByTagName("Var")
            for (slot in 0..3) {
                val image = (0 until images.length).map { images.item(it) }
                    .single { it.attributes.getNamedItem("name")?.nodeValue == "device_icon_$slot" }
                val originalImage = (0 until originalImages.length).map { originalImages.item(it) }
                    .single { it.attributes.getNamedItem("name")?.nodeValue == "device_icon_$slot" }
                assertEquals("@hpIconBase$slot", image.attributes.getNamedItem("srcExp").nodeValue)
                assertEquals("$name cell $slot keeps native fallback indexing",
                    originalImage.attributes.getNamedItem("srcid").nodeValue,
                    image.attributes.getNamedItem("srcid").nodeValue)
                val variable = (0 until variables.length).map { variables.item(it) }
                    .single { it.attributes.getNamedItem("name")?.nodeValue == "hpIconBase$slot" }
                assertEquals(WidgetPatchSpec.iconForCell(slot), variable.attributes.getNamedItem("expression").nodeValue)
            }
            val phone = (0 until images.length).map { images.item(it) }
                .single { it.attributes.getNamedItem("name")?.nodeValue == "chargeStatus_icon_multi_3" }
            assertEquals("#chargeIcon_visibility**#is_phone_3", phone.attributes.getNamedItem("visibility").nodeValue)
            assertTrue(phone.childNodes.length > 0)
            assertTrue(patched.contains("type=\"int\" extra=\"validUntilSec\""))
            assertFalse("No type=\"long\" BroadcastBinder variable should be emitted", patched.contains("type=\"long\""))
            val chargeBinder = patched.substringAfter("action=\"${WidgetChargeContract.ACTION}\"")
                .substringBefore("</BroadcastBinder>")
            assertTrue(chargeBinder.contains("<Trigger><FunctionCommand target=\"setDevicesInfo\" /></Trigger>"))
            assertTrue(patched.contains("ifCondition=\"${WidgetPatchSpec.ZERO_HEADSET}\""))
            assertTrue(patched.contains("ifCondition=\"${WidgetPatchSpec.ZERO_GAMEPAD}\""))
            for (base in listOf("hpbud", "hpbudr", "hpcase")) {
                for (theme in listOf("", "_dark")) {
                    assertTrue(patched.contains("'assets/$base$theme.webp'"))
                    val types = if (base == "hpbud") listOf(3) else listOf(3, 5)
                    for (type in types) assertTrue(
                        WidgetPatchSpec.ICONS.any { it.second == "assets/$base${theme}_$type.webp" }
                    )
                }
            }
            assertNull("已打补丁的模板不重复绑定", WidgetPatchSpec.patchManifest(patched))
        }
    }
}
