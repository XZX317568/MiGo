package me.hyperpods.bridge.protocol

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** Execute the synthetic slot append/clear commands and patched expressions after each update. */
class WidgetCellReplayTest {
    private val templates = listOf("wb_40156", "wb_40155", "wb_40154", "wb_20153")

    @Test fun coldQueryAloneRehydratesTheScreenshotWithoutAnyLayoutOrChargeBroadcast() {
        for (name in templates) {
            val replay = Replay(name)
            replay.values.keys.removeAll { it.startsWith("hp") }
            replay.update(100, 45, 48)
            replay.expect(listOf("L", "R", "C", "phone"))
            assertEquals(listOf(100, 45, 48, 46), replay.array("device_battery_level"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.values["time_sys"] = 1_796_700_031_000.0
            replay.expect(listOf("L", "R", "C", "phone"))
            replay.update(-1, 0, 54)
            replay.expect(listOf("R", "C", "phone", "empty"))
            replay.update(88, -1, -1, game = 55, wear = "35", stock = true)
            replay.expect(listOf("stock3", "stock5", if (name == "wb_20153") "stock1" else "stock2", "phone"))
            replay.update(0, -1, -1, game = 0, stock = true)
            replay.expect(listOf("empty", "empty", "empty", "empty"))
        }
    }

    @Test fun staleLayoutCannotTakeOverANewerRowAndWithdrawalClearsBothKindsOfArt() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(88, 66, 32)
            replay.layout(2, 1, 1)
            replay.expect(listOf("L", "R", "C", "phone"))
            replay.layout(0, 0, 0)
            // Without ownership the 20153 template hardcodes its wearable type to 1.
            replay.expect(listOf("stock3", "stock5", if (name == "wb_20153") "stock1" else "stock3", "phone"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.update(88, 66, 32)
            replay.expect(listOf("L", "R", "C", "phone"))
        }
    }

    @Test fun chargeExpiryDoesNotRelabelTheAccessoriesOrProlongTheirOriginalReading() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(100, 45, 48)
            replay.values["hpArtId"] = 2.0
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.values["hpArtId"] = 1.0
            assertEquals(listOf(1, 1, 1, 0), replay.bolts())
            replay.values["time_sys"] = 1_796_700_040_000.0
            replay.expect(listOf("L", "R", "C", "phone"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.values["time_sys"] = 1_796_700_600_000.0
            replay.expect(listOf("stock3", "stock5", "stock3", "phone"))
        }
    }

    @Test fun closingAndReopeningCompactCellsWithoutMovingTheirIdentity() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(100, 100, 94)
            replay.expect(listOf("L", "R", "C", "phone"))
            replay.update(100, -1, 94)
            replay.expect(listOf("L", "C", "phone", "empty"))
            assertEquals(listOf(100, 94, 46, 0), replay.array("device_battery_level"))
            replay.update(-1, 100, 94)
            replay.expect(listOf("R", "C", "phone", "empty"))
            replay.update(0, -1, -1)
            replay.expect(listOf("L", "phone", "empty", "empty"))
            replay.update(-1, -1, -1)
            replay.expect(listOf("empty", "empty", "empty", "empty"))
            // Stock headset after module withdrawal must retain the paired-ear ROM image.
            replay.values["airpodDeviceLevel"] = 70.0
            replay.run()
            replay.expect(listOf("stock3", "phone", "empty", "empty"))
            replay.update(100, 0, 0)
            replay.expect(listOf("L", "R", "C", "phone"))
        }
    }

    @Test fun aCaseOnlyReadingKeepsItsOwnArtworkAndBoltAfterRomCompaction() {
        for (name in templates) {
            val replay = Replay(name)
            for (caseLevel in listOf(50, 0)) {
                replay.update(-1, -1, caseLevel)
                replay.expect(listOf("C", "phone", "empty", "empty"))
                assertEquals(listOf(caseLevel, 46, 0, 0), replay.array("device_battery_level"))
                assertEquals(listOf(3, 0, 0, 0), replay.array("hpDeviceKind"))
                assertEquals(listOf(1, 0, 0, 0), replay.bolts())
            }
            replay.update(-1, -1, -1)
            replay.expect(listOf("empty", "empty", "empty", "empty"))
        }
    }

    @Test fun realPeripheralsAndChargingExpiryRetainStockImages() {
        for (name in templates) {
            val replay = Replay(name)
            val watch = if (name == "wb_20153") "stock1" else "stock2"
            replay.update(90, 80, 70, game = 60)
            replay.expect(listOf("L", "stock5", "R", "phone"))
            replay.update(90, -1, 70, wear = "55")
            replay.expect(listOf("L", "C", watch, "phone"))
            replay.update(90, -1, 70, handle = true)
            replay.expect(listOf("L", "stock4", "C", "phone"))
            replay.update(90, 80, 70, game = 60, wear = "55")
            replay.expect(listOf("L", "stock5", watch, "phone"))
            replay.update(-1, -1, -1, handle = true)
            replay.expect(listOf("stock4", "phone", "empty", "empty"))
            replay.update(100, -1, 94)
            replay.values.putAll(mapOf("hpChargeUntilSec" to 1_796_700_030.0, "time_sys" to 1_796_700_000_500.0,
                "hpChargeL" to 1.0, "hpChargeR" to 0.0, "hpChargeC" to 1.0))
            assertEquals(listOf(1, 1, 0, 0), replay.bolts())
            replay.values["time_sys"] = 1_796_700_030_000.0
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.expect(listOf("L", "C", "phone", "empty"))
        }
    }

    @Test fun onlyTheElevenSupportedArtIdsCanReplaceHostImagesOrShowAccessoryBolts() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(90, 80, 70)
            for (id in 1..11) {
                replay.values["hpDisplayArtId"] = id.toDouble()
                replay.values["hpArtId"] = id.toDouble()
                replay.expect(listOf("L", "R", "C", "phone"))
                assertEquals(listOf(1, 1, 1, 0), replay.bolts())
            }
            // Keep the stale owned cells and a future deadline; art ID alone must revoke them.
            for (id in listOf(-1, 0, 12, 30, Int.MAX_VALUE)) {
                replay.values["hpDisplayArtId"] = id.toDouble()
                replay.values["hpArtId"] = id.toDouble()
                replay.expect(listOf("stock3", "stock5", "stock3", "phone"))
                assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            }
            replay.values.remove("hpDisplayArtId")
            replay.expect(listOf("stock3", "stock5", "stock3", "phone"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
        }
    }

    @Test fun publisherSilenceExpiresCompactedArtworkWithoutAnotherBroadcastOrLayoutUpdate() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(-1, 80, 70)
            replay.expect(listOf("R", "C", "phone", "empty"))
            assertEquals(listOf(2, 3, 0, 0), replay.array("hpDeviceKind"))
            replay.values["hpDisplayUntilSec"] = 1_796_700_030.0
            replay.values["time_sys"] = 1_796_700_029_999.0
            replay.expect(listOf("R", "C", "phone", "empty"))
            assertEquals(listOf(1, 1, 0, 0), replay.bolts())
            for (now in listOf(1_796_700_030_000.0, 1_796_700_038_000.0)) {
                // No run()/update(): the expression itself must expire retained layout state.
                replay.values["time_sys"] = now
                replay.expect(listOf("stock3", "stock3", "phone", "empty"))
                assertEquals(listOf(0, 0, 0, 0), replay.bolts())
                assertEquals(listOf(2, 3, 0, 0), replay.array("hpDeviceKind"))
            }
            replay.values["time_sys"] = 1_796_700_000_500.0
            replay.values["hpDisplayUntilSec"] = 0.0
            replay.expect(listOf("stock3", "stock3", "phone", "empty"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
            replay.values.remove("hpDisplayUntilSec")
            replay.expect(listOf("stock3", "stock3", "phone", "empty"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
        }
    }

    @Test fun expiryLeavesRealWatchGamepadAndPhoneImagesUnchanged() {
        for (name in templates) {
            val replay = Replay(name)
            val watch = if (name == "wb_20153") "stock1" else "stock2"
            replay.update(90, 80, 70, game = 60, wear = "55")
            replay.expect(listOf("L", "stock5", watch, "phone"))
            replay.values["time_sys"] = 1_796_700_600_000.0
            replay.expect(listOf("stock3", "stock5", watch, "phone"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
        }
    }

    @Test fun anOwnedFourthCellExpiresWhileNativePeripheralsKeepTheirArtwork() {
        for (name in templates) {
            val replay = Replay(name)
            replay.update(90, -1, 70, game = 60, handle = true)
            replay.expect(listOf("L", "stock4", "stock5", "C"))
            assertEquals(listOf(1, 0, 0, 1), replay.bolts())
            replay.values["time_sys"] = 1_796_700_600_000.0
            replay.expect(listOf("stock3", "stock4", "stock5", "stock3"))
            assertEquals(listOf(0, 0, 0, 0), replay.bolts())
        }
    }

    private class Replay(name: String) {
        val values = mutableMapOf<String, Any>()
        private val arrays = mutableMapOf<String, MutableList<Double>>()
        private val document: org.w3c.dom.Document
        private val function: Element
        private val vars: Map<String, String>
        init {
            // 40156 on the device differs from 40155 in a single phone caption. Check the
            // normalized hash of the actual clean manifest rather than copying 92 KB of XML.
            val fixture = if (name == "wb_40156") "wb_40155" else name
            val xml = javaClass.getResourceAsStream("/widget/$fixture.xml")!!.bufferedReader().use { it.readText() }
            val original = if (name == "wb_40156") xml.replace("\n", "\r\n") else xml
            val patched = WidgetPatchSpec.patchManifest(original) ?: error(WidgetPatchSpec.lastFailedAnchor ?: "patch")
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            document = factory.newDocumentBuilder().parse(ByteArrayInputStream(patched.toByteArray()))
            function = elements("Function").single { it.getAttribute("name") == "setDevicesInfo" }
            vars = elements("Var").filter { it.getAttribute("name").startsWith("hp") }
                .associate { it.getAttribute("name") to it.getAttribute("expression") }
            for (key in listOf("device_type", "device_battery_level", "hpDeviceKind")) arrays[key] = MutableList(4) { 0.0 }
            values["deviceIcon_multi"] = "stock.webp"
            values.putAll(mapOf("hpArtId" to 1.0, "hpChargeUntilSec" to 1_796_700_030.0, "time_sys" to 1_796_700_000_500.0,
                "hpChargeL" to 1.0, "hpChargeR" to 1.0, "hpChargeC" to 1.0))
        }
        fun update(left: Int, right: Int, case: Int, game: Int = -1, wear: String? = null,
                   handle: Boolean = false, stock: Boolean = false) {
            val slots = OfficialHeadsetSlotLayout.resolve(left, right, case, wear, 2, game)
            val row = mutableMapOf<String, Any>("headsetBattery" to slots.headset.toDouble(),
                "gamingControllerBattery" to slots.gamepad.toDouble(), "wearableBattery" to (slots.wearable ?: ""),
                "wearableType" to slots.wearableType.toDouble())
            if (!stock) {
                val fields = WidgetDisplayContract.values(slots, 1, 1_000L, 1_500L, 1_796_700_000_500L)
                for ((key, value) in WidgetDisplayContract.columns.zip(fields)) row[key] = value.toDouble()
            }
            values.putAll(mapOf("handleStatus" to if (handle) 1.0 else 0.0, "handleDeviceLevel" to 65.0,
                "batteryLevel" to 46.0))
            bind(elements("ContentProviderBinder").single { it.getAttribute("name") == "getDeviceBattery" }, "column", row)
        }
        fun layout(game: Int, wear: Int, headset: Int) = bind(elements("BroadcastBinder").single {
            it.getAttribute("action") == WidgetLayoutContract.ACTION
        }, "extra", mapOf("slotG" to game.toDouble(), "slotW" to wear.toDouble(), "hasHeadset" to headset.toDouble()))

        private fun bind(binder: Element, attr: String, row: Map<String, Any>) {
            for (v in children(binder).filter { it.tagName == "Variable" }) {
                // Treat absent columns as untouched, as on a host that skips unknown names.
                row[v.getAttribute(attr)]?.let { values[v.getAttribute("name")] = it }
            }
            val trigger = children(binder).single { it.tagName == "Trigger" }
            val condition = trigger.getAttribute("condition")
            if (condition.isEmpty() || num(eval(condition)) != 0.0) children(trigger).forEach {
                if (it.getAttribute("target") != "refreshMaterialLayer") execute(it)
            }
        }
        fun array(key: String) = arrays.getValue(key).map { it.toInt() }
        fun run() { children(function).forEach(::execute) }
        fun bolts() = (0..3).map { slot ->
            val img = elements("Image").single { it.getAttribute("name") == "hpChargeIcon_$slot" }
            num(eval(img.getAttribute("visibility"))).toInt()
        }
        fun expect(expected: List<String>) {
            for (dark in listOf(0.0, 1.0)) {
                values["__darkmode"] = dark
                val actual = (0..3).map { slot ->
                    val image = elements("Image").single { it.getAttribute("name") == "device_icon_$slot" }
                    val base = eval(image.getAttribute("srcExp")).toString()
                    val type = num(eval(image.getAttribute("srcid"))).toInt()
                    val kind = when {
                        base.contains("hpbudr") -> "R"
                        base.contains("hpbud") -> "L"
                        base.contains("hpcase") -> "C"
                        type == -1 -> "empty"
                        type == 0 -> "phone"
                        else -> "stock$type"
                    }
                    if (kind in listOf("L", "R", "C")) {
                        val path = base.removeSuffix(".webp") + "_$type.webp"
                        assertTrue("Missing image $path", WidgetPatchSpec.ICONS.any { it.second == path })
                    }
                    kind
                }
                assertEquals(expected, actual)
            }
        }
        private fun elements(tag: String): List<Element> = document.getElementsByTagName(tag).let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as Element }
        }
        private fun children(e: Element) = (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }
        private fun execute(e: Element) {
            when (e.tagName) {
                "IfCommand" -> if (num(eval(e.getAttribute("ifCondition"))) != 0.0) children(e).forEach(::execute)
                "Consequent" -> children(e).forEach(::execute)
                "LoopCommand" -> repeat(e.getAttribute("count").toInt()) {
                    if (num(eval(e.getAttribute("loopCondition"))) != 0.0) children(e).forEach(::execute)
                }
                "VariableCommand" -> {
                    val name = e.getAttribute("name")
                    if (name.startsWith("talkback")) return // Accessibility text has no influence on device order.
                    val value = eval(e.getAttribute("expression"))
                    val index = e.getAttribute("index")
                    if (index.isEmpty()) values[name] = value else {
                        val i = num(eval(index)).toInt()
                        check(i in 0..3) { "ROM array overflow $name[$i]" }
                        arrays.getValue(name)[i] = num(value)
                    }
                }
                "FunctionCommand" -> {
                    val target = e.getAttribute("target")
                    children(elements("Function").single { it.getAttribute("name") == target }).forEach(::execute)
                }
                else -> error("Unsupported command ${e.tagName}")
            }
        }
        private fun num(v: Any) = (v as? Number)?.toDouble() ?: v.toString().toDoubleOrNull() ?: 0.0
        private fun split(s: String, token: String): List<String> {
            var depth = 0; var quoted = false; var start = 0; var i = 0
            val parts = mutableListOf<String>()
            while (i < s.length) {
                when (s[i]) { '\'' -> quoted = !quoted; '(', '[' -> if (!quoted) depth++; ')', ']' -> if (!quoted) depth-- }
                if (!quoted && depth == 0 && s.startsWith(token, i)) { parts += s.substring(start, i); i += token.length; start = i }
                else i++
            }
            parts += s.substring(start)
            return parts
        }
        private fun eval(raw: String): Any {
            val s = raw.trim()
            if (s.startsWith("'") && s.endsWith("'")) return s.substring(1, s.length - 1)
            if (s.startsWith("(") && s.endsWith(")")) {
                var depth = 0; var quoted = false; var balanced = true
                for (i in 0 until s.length - 1) {
                    when (s[i]) { '\'' -> quoted = !quoted; '(', '[' -> if (!quoted) depth++; ')', ']' -> if (!quoted) depth-- }
                    if (!quoted && depth == 0) { balanced = false; break }
                }
                if (balanced) return eval(s.substring(1, s.length - 1))
            }
            val andParts = split(s, "**")
            if (andParts.size >= 2) return if (andParts.all { num(eval(it)) != 0.0 }) 1.0 else 0.0
            for (op in listOf("!=", "==", "}", "{", "+", "/", "*")) {
                val args = split(s, op)
                if (args.size == 2) {
                    val l = num(eval(args[0])); val r = num(eval(args[1]))
                    return when (op) { "!=" -> if (l != r) 1.0 else 0.0; "==" -> if (l == r) 1.0 else 0.0
                        "}" -> if (l > r) 1.0 else 0.0; "{" -> if (l < r) 1.0 else 0.0
                        "+" -> l + r; "/" -> l / r; else -> l * r }
                }
            }
            if (s.startsWith("!")) return if (num(eval(s.drop(1))) == 0.0) 1.0 else 0.0
            if (s.startsWith("ifelse(")) {
                val args = split(s.substring(7, s.length - 1), ",")
                return eval(if (num(eval(args[0])) != 0.0) args[1] else args[2])
            }
            if (s.startsWith("strIsEmpty(")) return if (eval(s.substring(11, s.length - 1)).toString().isEmpty()) 1.0 else 0.0
            if (s.startsWith("int(")) return num(eval(s.substring(4, s.length - 1))).toInt().toDouble()
            if (s.startsWith("#") || s.startsWith("@")) {
                val key = s.drop(1)
                if (key.contains('[')) return arrays.getValue(key.substringBefore('['))[num(eval(key.substringAfter('[').dropLast(1))).toInt()]
                return values[key] ?: vars[key]?.let { eval(it) } ?: 0.0
            }
            return s.toDoubleOrNull() ?: error("Unsupported expression: $s")
        }
    }
}
