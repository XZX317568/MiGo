package me.hyperpods.bridge.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 官方小组件补丁规则（App 里的一键修复靠它）。
 *
 * 这里钉的是**安全阀**：锚点不全必须整体失败（返回 null），不能写半成品 ——
 * 半成品会让桌面小组件加载失败，而用户只会看到「小组件没了」。
 */
class WidgetPatchSpecTest {
    @Test fun missingZeroGuardsAbortsAndOldV2RequiresUpgrade() {
        assertNull(WidgetPatchSpec.patchManifest(manifest().replace("ifCondition=\"#airpodDeviceLevel}0\"", "ifCondition=\"0\"")))
        val fresh = WidgetPatchSpec.patchManifest(manifest())!!
        assertFalse(WidgetPatchSpec.chargeLayoutCurrent(fresh.replace(WidgetPatchSpec.BATTERY_REVISION, "old")))
        assertTrue(fresh.contains("type=\"int\" extra=\"validUntilSec\""))
        assertFalse("HyperOS 4 MAML BroadcastBinder must not rely on type=\"long\"", fresh.contains("type=\"long\""))
        val chargeBinder = fresh.substringAfter("action=\"${WidgetChargeContract.ACTION}\"")
            .substringBefore("</BroadcastBinder>")
        assertTrue(chargeBinder.contains("<Trigger><FunctionCommand target=\"setDevicesInfo\" /></Trigger>"))
        assertTrue(fresh.contains("FunctionCommand target=\"setDevicesInfo\""))
    }


    @Test fun outlineRevisionUpgradesProductArtAndFollowsSystemTheme() {
        val fresh = WidgetPatchSpec.patchManifest(manifest())!!
        assertEquals(if (BuildConfig.PUBLIC_ARTWORK) "hpTextArt2" else "hpOutlineArt3", WidgetPatchSpec.ART_REVISION)
        assertEquals(11, WidgetPatchSpec.OFFICIAL_ART_COUNT)
        for (old in listOf("old", "hpAppleArt1", "hpOutlineArt1", "hpOutlineArt2", "hpTextArt1", if (BuildConfig.PUBLIC_ARTWORK) "hpOutlineArt3" else "hpTextArt2") + (1..4).map { "hpPairingArt$it" }) {
            val stale = fresh.replace(WidgetPatchSpec.ART_REVISION, old)
            assertFalse("$old 必须从官方备份升级", WidgetPatchSpec.chargeLayoutCurrent(stale))
            assertNull("不能在旧补丁上叠加绑定", WidgetPatchSpec.patchManifest(stale))
        }
        // Keep the outlines and public broadcast contract; only live supported art may replace the host.
        assertTrue(fresh.contains("type=\"int\" extra=\"artId\""))
        assertTrue(fresh.contains("type=\"int\" extra=\"validUntilSec\""))
        for (base in listOf("hpbud", "hpbudr", "hpcase")) {
            assertTrue(fresh.contains("ifelse(#__darkmode==0,'assets/$base.webp','assets/${base}_dark.webp')"))
        }
        for (slot in 0..3) {
            for (expression in listOf(WidgetPatchSpec.iconForCell(slot), WidgetPatchSpec.boltForCell(slot))) {
                assertTrue(expression.contains("#hpDisplayArtId}0"))
                assertTrue(expression.contains("#hpDisplayArtId{12"))
                assertTrue(expression.contains("#hpDisplayUntilSec}int(#time_sys/1000)"))
                assertTrue(fresh.contains(expression))
            }
            assertFalse(WidgetPatchSpec.iconForCell(slot).contains("#hpCharge"))
            assertTrue(WidgetPatchSpec.boltForCell(slot).contains("#hpArtId==#hpDisplayArtId"))
            assertTrue(WidgetPatchSpec.boltForCell(slot).contains("#hpChargeUntilSec}int(#time_sys/1000)"))
            assertTrue(WidgetPatchSpec.iconForCell(slot).endsWith(",@deviceIcon_multi)"))
        }
        assertTrue(WidgetPatchSpec.chargeLayoutCurrent(fresh))
    }

    @Test fun currentMarkerCannotHideMissingArtworkLeaseOrSupportedIdGuard() {
        val fresh = WidgetPatchSpec.patchManifest(manifest())!!
        for (slot in 0..3) {
            val expression = WidgetPatchSpec.iconForCell(slot)
            for (broken in listOf(
                expression.replace("#hpDisplayUntilSec}int(#time_sys/1000)", "1"),
                expression.replace("#hpDisplayArtId{12", "1"),
                expression.replace("#hpDisplayArtId}0", "1"),
                "@hpBudBaseL"
            )) {
                assertFalse("slot $slot must validate its effective artwork guard",
                    WidgetPatchSpec.chargeLayoutCurrent(fresh.replace(expression, broken)))
            }
            assertFalse("slot $slot must actually use the guarded variable",
                WidgetPatchSpec.chargeLayoutCurrent(fresh.replace("srcExp=\"@hpIconBase$slot\"", "srcExp=\"@hpBudBaseL\"")))
            assertFalse("slot $slot must retain native image indexing",
                WidgetPatchSpec.chargeLayoutCurrent(fresh.replace("srcid=\"#device_type[$slot]\"", "srcid=\"3\"")))
        }
        assertFalse("WIDGET_CHARGE must bind int epoch seconds",
            WidgetPatchSpec.chargeLayoutCurrent(fresh.replace("type=\"int\" extra=\"validUntilSec\"", "type=\"long\" extra=\"validUntil\"")))
        assertFalse("WIDGET_CHARGE must trigger setDevicesInfo on frameRate=0 widgets",
            WidgetPatchSpec.chargeLayoutCurrent(fresh.replaceFirst("<Trigger><FunctionCommand target=\"setDevicesInfo\" /></Trigger>", "")))
    }

    @Test fun staleOrIncompleteProviderBindingsCannotLookCurrent() {
        val original = currentRomManifest()
        val fresh = WidgetPatchSpec.patchManifest(original)!!
        for (key in WidgetDisplayContract.columns) {
            val damaged = fresh.replace("column=\"$key\"", "column=\"missing\"")
            assertTrue(fresh != damaged)
            assertFalse(WidgetPatchSpec.chargeLayoutCurrent(damaged))
        }
        assertFalse(WidgetPatchSpec.chargeLayoutCurrent(fresh.replace(WidgetPatchSpec.DISPLAY_REVISION, "old")))
        assertNull(WidgetPatchSpec.patchManifest(original.replace("name=\"getDeviceBattery\"", "name=\"unknown\"")))
        assertNull(WidgetPatchSpec.patchManifest(original.replace("column=\"gamingControllerBattery\"", "column=\"missing\"")))
    }

    private fun currentRomManifest(): String = javaClass.getResourceAsStream("/widget/wb_20153.xml")!!
        .bufferedReader().use { it.readText() }
    private fun manifest(): String = currentRomManifest().replace(Regex("int\\(#device_type\\[(\\d)]\\)"), "#device_type[$1]")

    @Test
    fun patchesAllAnchorsAndMarksItself() {
        val src = manifest()
        assertFalse("原始包不算已打补丁", WidgetPatchSpec.alreadyPatched(src))
        assertEquals("原始包是 NONE", WidgetPatchSpec.State.NONE, WidgetPatchSpec.state(src))
        assertTrue("要能认出这是设备电量小组件", WidgetPatchSpec.isBatteryWidget(src))
        val out = WidgetPatchSpec.patchManifest(src)
        assertNotNull("锚点齐全时必须成功", out)
        val text = out!!
        assertTrue("要有广播绑定", text.contains("me.hyperpods.bridge.action.WIDGET_CHARGE"))
        assertTrue("三个充电变量都在", text.contains("hpChargeL") && text.contains("hpChargeR") && text.contains("hpChargeC"))
        assertEquals("四格的图标基名（定义）", 4, Regex("<Var name=\"hpIconBase[0123]\"").findAll(text).count())
        assertTrue("槽位归属要有独立通道", text.contains("me.hyperpods.bridge.action.WIDGET_LAYOUT"))
        assertTrue("两个槽都要按归属选", text.contains("#hpSlotG==1") && text.contains("#hpSlotW==1"))
        assertTrue("第一格用 ifelse 选耳", text.contains(WidgetPatchSpec.boltForCell(0)))
        assertTrue("第二格用 ifelse 选右耳或盒子", text.contains(WidgetPatchSpec.boltForCell(1)))
        assertTrue("第三格用 ifelse 选右耳或盒子", text.contains(WidgetPatchSpec.boltForCell(2)))
        assertFalse("旧的乘法比较式不能再写进去", text.contains("#hpChargeL**#device_type[0]==3"))
        assertFalse("括号乘比较式不能再写进去", text.contains("((#hpSlot0==1)**"))
        assertTrue("打过补丁要认得出来（重复点不叠加）", WidgetPatchSpec.alreadyPatched(text))
        assertEquals("新补丁是 V2", WidgetPatchSpec.State.V2, WidgetPatchSpec.state(text))
        assertTrue("刚打出来的比较式才算当前规则", WidgetPatchSpec.chargeLayoutCurrent(text))
    }

    /** 标记同是 hpLayoutV2 时，旧比较式和还带着透明动画的包都不能当成已修好。 */
    @Test
    fun anOlderV2WithoutParenthesesIsNotCurrent() {
        val fresh = WidgetPatchSpec.patchManifest(manifest())!!
        val multiplied = fresh.replace(WidgetPatchSpec.boltForCell(0), "#hpChargeL**#device_type[0]==3")
        val parenthesized = fresh.replace(
            WidgetPatchSpec.boltForCell(0),
            "((#hpSlot0==1)**(#device_type[0]==3)**#hpChargeR)||((#hpSlot0!=1)**(#device_type[0]==3)**#hpChargeL)"
        )
        for (stale in listOf(multiplied, parenthesized)) {
            assertEquals("旧比较式仍是 V2 标记", WidgetPatchSpec.State.V2, WidgetPatchSpec.state(stale))
            assertTrue("标记仍能挡住就地重打", WidgetPatchSpec.alreadyPatched(stale))
            assertFalse("少了当前 ifelse 就不能当成已修好", WidgetPatchSpec.chargeLayoutCurrent(stale))
            assertNull("旧 V2 不许就地重打", WidgetPatchSpec.patchManifest(stale))
        }
    }

    @Test fun phoneAnimationsRemainInEveryCellAndAccessoryBoltsAreIndependent() {
        val src = manifest()
        val patched = WidgetPatchSpec.patchManifest(src)!!
        for (slot in 0..3) {
            fun block(text: String, name: String) = text.substringAfter("<Image name=\"$name\"").substringBefore("</Image>")
            val name = "chargeStatus_icon_multi_$slot"
            assertEquals("phone animation stays byte-for-byte", block(src, name), block(patched, name))
            val accessory = block(patched, "hpChargeIcon_$slot")
            assertTrue(accessory.contains("alpha=\"255\""))
            assertTrue(accessory.contains(WidgetPatchSpec.boltForCell(slot)))
            assertFalse(accessory.contains("Animation"))
        }
        assertFalse(WidgetPatchSpec.chargeLayoutCurrent(patched.replace(WidgetPatchSpec.CELL_REVISION, "old")))
    }

    /**
     * 2026-10-22 审查 P1：补丁标记必须带代次。
     *
     * 真机上确实存在 `mamlcharge1` 那批打过的包（只有 WIDGET_CHARGE 绑定，没有 WIDGET_LAYOUT）。
     * 以前判据是一个固定串 `hpChargeL`，那种包永远被判成"已打过补丁"，于是 manifest 一个字不改、
     * 只换图标、还报「已换图标」—— 槽位归属永远没有，图标退回官方那套（假成功）。
     */
    @Test
    fun theOldPatchGenerationIsRecognisedAsUpgradable() {
        // 模拟 mamlcharge1 那批的产物：有 hpChargeL 变量，但没有 V2 标记、没有 WIDGET_LAYOUT。
        val v1 = manifest()
            .replace("</VariableBinders>",
                "<BroadcastBinder action=\"me.hyperpods.bridge.action.WIDGET_CHARGE\">" +
                    "<Variable name=\"hpChargeL\" type=\"int\" extra=\"chargeLeft\" />" +
                    "</BroadcastBinder></VariableBinders>")
        assertEquals("老补丁必须认成 V1", WidgetPatchSpec.State.V1, WidgetPatchSpec.state(v1))
        assertFalse("V1 不算「已是最新」", WidgetPatchSpec.alreadyPatched(v1))
        assertNull("V1 不许就地重打（会叠出两份绑定）", WidgetPatchSpec.patchManifest(v1))
        assertNotNull("锚点失败要说清是哪一条", WidgetPatchSpec.lastFailedAnchor)
    }

    /** 锚点对不上时必须留下**是哪一条、命中几次**，否则日志只有"跳过"（历史静默失效形态）。 */
    @Test
    fun aFailedAnchorIsReported() {
        val broken = manifest().replace("</VariableBinders>", "")
        assertNull(WidgetPatchSpec.patchManifest(broken))
        val why = WidgetPatchSpec.lastFailedAnchor
        assertNotNull("失败必须留下锚点诊断", why)
        assertTrue("要带命中次数：$why", why!!.startsWith("hits="))
    }

    @Test
    fun aMissingAnchorAbortsInsteadOfWritingHalfAPatch() {
        val broken = manifest().replace("srcExp=\"@deviceIcon_multi\" srcid=\"#device_type[1]\">", "")
        assertNull("少一个锚点就必须整体放弃", WidgetPatchSpec.patchManifest(broken))
    }

    @Test
    fun currentRomIntSrcIdKeepsStockFallbackForAllCells() {
        val out = WidgetPatchSpec.patchManifest(currentRomManifest())
        assertNotNull(WidgetPatchSpec.lastFailedAnchor, out)
        val text = out!!
        for (i in 0..3) {
            assertTrue(
                text.contains("srcExp=\"@hpIconBase$i\" srcid=\"int(#device_type[$i])\">")
            )
            assertFalse(text.contains("srcExp=\"@deviceIcon_multi\" srcid=\"int(#device_type[$i])\">"))
        }
        assertTrue(
            "手机槽仍用官方图标",
            text.contains("ifelse(#hpDeviceKind[3]==3,@hpCaseBase,@deviceIcon_multi)")
        )
        assertTrue(WidgetPatchSpec.alreadyPatched(text))
    }

    @Test
    fun rebuildKeepsOtherEntriesAndAddsIcons() {
        val zip = buildString { }.let { _ ->
            val buf = ByteArrayOutputStream()
            ZipOutputStream(buf).use { z ->
                z.putNextEntry(ZipEntry("manifest.xml")); z.write(manifest().toByteArray())
                z.putNextEntry(ZipEntry("assets/other.webp")); z.write(byteArrayOf(1, 2, 3))
            }
            buf.toByteArray()
        }
        val icons = mapOf("assets/hpbud_3.webp" to byteArrayOf(9, 9))
        val out = WidgetPatchZip.rebuild(zip, WidgetPatchSpec.patchManifest(manifest())!!, icons)
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(out)).use { zin ->
            var e = zin.nextEntry
            while (e != null) { names += e.name; e = zin.nextEntry }
        }
        assertTrue("原有条目要保留", names.contains("assets/other.webp"))
        assertTrue("图标要加进去", names.contains("assets/hpbud_3.webp"))
        assertTrue("manifest 还在", names.contains("manifest.xml"))
    }

    /** 打第二遍补丁时图标必须**原地替换**，不能在包里再追加一份（桌面引擎读第一个 → 旧图标一直生效）。 */
    @Test
    fun rebuildingTwiceReplacesIconsInsteadOfDuplicatingThem() {
        val zip = zipOf("assets/other.webp" to byteArrayOf(1, 2, 3))
        val first = mapOf("assets/hpbud_3.webp" to byteArrayOf(1, 1, 1))
        val patched = WidgetPatchZip.rebuild(zip, WidgetPatchSpec.patchManifest(manifest())!!, first)
        val second = mapOf("assets/hpbud_3.webp" to byteArrayOf(2, 2, 2))
        val again = WidgetPatchZip.rebuild(patched, WidgetPatchSpec.patchManifest(manifest())!!, second)
        val entries = entriesOf(again)
        assertEquals("同名图标只能有一个条目", 1, entries.count { it == "assets/hpbud_3.webp" })
        assertArrayEquals("图标内容要是新版的", byteArrayOf(2, 2, 2), readOf(again, "assets/hpbud_3.webp"))
        assertArrayEquals("不相关条目原样保留", byteArrayOf(1, 2, 3), readOf(again, "assets/other.webp"))
    }

    /** 「已打过补丁、图标是不是这一版」是换图标那条路的判据：缺条目 / 字节不同都得算过期。 */
    @Test
    fun iconsUpToDateIsFalseWhenStaleOrMissing() {
        val zip = zipOf("assets/other.webp" to byteArrayOf(7))
        val fresh = mapOf("assets/hpbud_3.webp" to byteArrayOf(1, 1, 1))
        val patched = WidgetPatchZip.rebuild(zip, WidgetPatchSpec.patchManifest(manifest())!!, fresh)
        assertTrue("刚打进去的就是最新", WidgetPatchZip.iconsUpToDate(patched, fresh))
        assertFalse("换了一版图标就不算最新", WidgetPatchZip.iconsUpToDate(patched, mapOf("assets/hpbud_3.webp" to byteArrayOf(9, 9))))
        assertFalse("包里缺这个图标的条目也算过期", WidgetPatchZip.iconsUpToDate(zip, fresh))
        assertFalse("空图标集不算最新", WidgetPatchZip.iconsUpToDate(patched, emptyMap()))
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val buf = ByteArrayOutputStream()
        ZipOutputStream(buf).use { z ->
            z.putNextEntry(ZipEntry("manifest.xml")); z.write(manifest().toByteArray())
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name)); z.write(bytes)
            }
        }
        return buf.toByteArray()
    }

    private fun entriesOf(zip: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
            var e = zin.nextEntry
            while (e != null) { names += e.name; zin.closeEntry(); e = zin.nextEntry }
        }
        return names
    }

    private fun readOf(zip: ByteArray, name: String): ByteArray? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == name) return zin.readBytes()
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        return null
    }
}
