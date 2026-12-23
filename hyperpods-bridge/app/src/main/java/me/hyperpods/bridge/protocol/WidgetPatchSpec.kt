package me.hyperpods.bridge.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import me.hyperpods.bridge.ModuleContract

/**
 * 官方桌面「电池」小组件（com.miui.home 的 MAML 包）的补丁规则。
 *
 * 为什么要在 App 里现场打：桌面/主题更新会把改过的那份包换掉，推一个**写死版本**的包会和
 * 新 MAML 对不上（图标 id、变量名都可能变）。这里对**当前那份包**做字符串替换 + 加图标；
 * 任何一处锚点找不到就整体放弃并报错，绝不写半成品（半成品会让小组件直接加载失败）。
 *
 * 三份电量齐全且无其它外设时，布局为上排左/右耳、下排充电盒/手机。
 * [WidgetLayoutContract] 描述耳机、手柄、穿戴数据源里的归属；MAML 跳过空来源后会压紧排列。
 * 在 setDevicesInfo 追加每个设备时记录实际格的归属，图标与闪电随设备移动。
 */
object WidgetPatchSpec {

    /**
     * 补丁标记（写进 manifest，重复点不会叠加）。
     *
     * **必须带版本号**（2026-10-22 审查 P1）：原来只有一个固定串 `hpChargeL`，于是
     * 「已打过补丁」的判定对**所有历史版本**都为真，`OfficialWidgetPatcher` 的 `already`
     * 分支又**一个字都不改 manifest** —— 补丁规则升级后（`mamlcharge1` → `slotorder2`
     * 那次加了 `WIDGET_LAYOUT` 绑定与 `hpSlotG/hpSlotW`），老包永远升不上来，还报「已换图标」。
     * 现在 V2 单独一个标记：老包能被认出来，走「从干净备份重来一遍」的升级路径。
     */
    const val MARKER = "hpLayoutV2"
    const val BATTERY_REVISION = "hpBatteryTruth1"
    val ART_REVISION = if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) "hpTextArt2" else "hpOutlineArt3"
    const val OFFICIAL_ART_COUNT = 11

    /** 第一版标记（没有槽位归属绑定）。只用于**认出**老补丁，不再写进新包。 */
    const val MARKER_V1 = "hpChargeL"

    // Screen cells are compacted by setDevicesInfo. Kind 0 is stock, 1 left, 2 right, 3 case.
    const val CELL_REVISION = "hpDynamicCells1"
    // A provider query can be the first thing a newly inflated widget receives. The slot map,
    // model and deadline must come from that row, even if neither broadcast was delivered.
    const val DISPLAY_REVISION = "hpCursorArt1"
    private val activeArt =
        "(#hpDisplayArtId}0)**(#hpDisplayArtId{${OFFICIAL_ART_COUNT + 1})**(#hpDisplayUntilSec}int(#time_sys/1000))"
    private val activeCharge = "$activeArt**(#hpArtId==#hpDisplayArtId)**(#hpChargeUntilSec}int(#time_sys/1000))"
    fun iconForCell(slot: Int): String =
        "ifelse($activeArt,ifelse(#hpDeviceKind[$slot]==1,@hpBudBaseL,ifelse(#hpDeviceKind[$slot]==2,@hpBudBaseR,ifelse(#hpDeviceKind[$slot]==3,@hpCaseBase,@deviceIcon_multi))),@deviceIcon_multi)"

    fun boltForCell(slot: Int): String =
        "ifelse($activeCharge,ifelse(#hpDeviceKind[$slot]==1,#hpChargeL,ifelse(#hpDeviceKind[$slot]==2,#hpChargeR,ifelse(#hpDeviceKind[$slot]==3,#hpChargeC,0))),0)"

    // Keep the native projection: like gamingControllerBattery on 40156, extra columns are
    // read by name from the returned MatrixCursor. A stock row can omit all extra columns.
    // Clear the staging variables after every query, so an omitted column cannot reuse a
    // previous AirPods row when a native peripheral takes over.
    private const val DEVICE_BINDER = "<ContentProviderBinder name=\"getDeviceBattery\""
    private const val DEVICE_TRIGGER = "<Trigger>"
    private fun deviceBinder(xml: String): String? {
        val start = xml.indexOf(DEVICE_BINDER)
        if (start < 0 || start != xml.lastIndexOf(DEVICE_BINDER)) return null
        val end = xml.indexOf("</ContentProviderBinder>", start)
        if (end < 0) return null
        return xml.substring(start, end).takeIf {
            it.contains(DATA_HINT) && it.contains("column=\"gamingControllerBattery\"") &&
                it.contains(DEVICE_TRIGGER) && it.contains("<FunctionCommand target=\"setDevicesInfo\"")
        }
    }

    private fun displayBinding(nl: String): String = buildString {
        append("<!-- $DISPLAY_REVISION -->")
        for (key in WidgetDisplayContract.columns)
            append(nl + "            <Variable name=\"row$key\" type=\"int\" column=\"$key\" />")
        append(nl + "            $DEVICE_TRIGGER")
        for (key in WidgetDisplayContract.columns) {
            append(nl + "                <VariableCommand name=\"$key\" type=\"int\" expression=\"#row$key\" />")
            append(nl + "                <VariableCommand name=\"row$key\" type=\"int\" expression=\"0\" />")
        }
    }

    // Positive legacy broadcasts may be delayed or throttled. Only an explicit withdrawal
    // may change a displayed row outside the provider trigger.
    private fun withdrawalBinding(nl: String): String = buildString {
        append("        <BroadcastBinder action=\"${WidgetLayoutContract.ACTION}\">")
        append(nl + "            <Variable name=\"hpNoticeG\" type=\"int\" extra=\"${WidgetLayoutContract.EXTRA_SLOT_G}\" />")
        append(nl + "            <Variable name=\"hpNoticeW\" type=\"int\" extra=\"${WidgetLayoutContract.EXTRA_SLOT_W}\" />")
        append(nl + "            <Variable name=\"hpNoticeH\" type=\"int\" extra=\"${WidgetLayoutContract.EXTRA_HAS_HEADSET}\" />")
        append(nl + "            <Trigger condition=\"(#hpNoticeG==0)**(#hpNoticeW==0)**(#hpNoticeH==0)\">")
        for (key in WidgetDisplayContract.columns)
            append(nl + "                <VariableCommand name=\"$key\" type=\"int\" expression=\"0\" />")
        append(nl + "                <FunctionCommand target=\"setDevicesInfo\" />")
        append(nl + "            </Trigger>" + nl + "        </BroadcastBinder>" + nl)
    }

    const val ZERO_HEADSET = "ifelse(#airpodDeviceLevel}0,1,ifelse(#hpHasHeadset,#airpodDeviceLevel==0,0))"
    const val ZERO_GAMEPAD = "ifelse(#gamepadDeviceLevel}0,1,ifelse(#hpSlotG!=0,#gamepadDeviceLevel==0,0))"

    /** 触发补丁。⚠ 接收器用签名级权限注册，**adb shell 直接 `am broadcast` 会被系统丢弃**，必须走 root。 */
    const val ACTION = "me.hyperpods.bridge.action.WIDGET_PATCH"
    const val PERMISSION = ModuleContract.BATTERY_METADATA_PERMISSION

    val LAUNCHER = WidgetHosts.HOME.packageName
    val FIND_ROOT = WidgetHosts.HOME.resourceRoot

    private const val DATA_HINT = "getWearableAndHeadSetData"

    /** APK 里的图标 → 打进 MAML 包的路径（多图元素：`assets/<基名>_<type>.webp`）。 */
    /**
     * 多图元素的文件名是 `assets/<基名>_<槽位 type>.webp` —— 所以同一个图标要按可能的 type 各放一份：
     *  · 右耳可能落在手柄槽（type 5）或穿戴槽（type 3，手柄被真设备占着时）；
     *  · 充电盒可能落在穿戴槽（type 3）或手柄槽（type 5，有真手表时）。
     * 少给一份就是**静默空图标**（真机 2026-10-22 踩到）。
     */
    val ICONS = listOf(
        "widgetpatch/hp_bud_left.webp" to "assets/hpbud_3.webp",
        "widgetpatch/hp_bud_left_dark.webp" to "assets/hpbud_dark_3.webp",
        "widgetpatch/hp_bud_right.webp" to "assets/hpbudr_3.webp",
        "widgetpatch/hp_bud_right_dark.webp" to "assets/hpbudr_dark_3.webp",
        "widgetpatch/hp_bud_right.webp" to "assets/hpbudr_5.webp",
        "widgetpatch/hp_bud_right_dark.webp" to "assets/hpbudr_dark_5.webp",
        "widgetpatch/hp_case.webp" to "assets/hpcase_3.webp",
        "widgetpatch/hp_case_dark.webp" to "assets/hpcase_dark_3.webp",
        "widgetpatch/hp_case.webp" to "assets/hpcase_5.webp",
        "widgetpatch/hp_case_dark.webp" to "assets/hpcase_dark_5.webp"
    )

    /** 这份 manifest 处于哪个补丁代次。V1 = 老补丁（没有槽位归属绑定），必须升级。 */
    enum class State { NONE, V1, V2 }

    fun state(manifest: String): State = when {
        // V2 里也含 hpChargeL（那是它的变量名），所以必须先判 V2。
        manifest.contains(MARKER) -> State.V2
        manifest.contains(MARKER_V1) -> State.V1
        else -> State.NONE
    }

    fun alreadyPatched(manifest: String): Boolean = state(manifest) == State.V2

    /** Older V2 packages are rebuilt from the clean backup, never patched in place. */
    fun chargeLayoutCurrent(manifest: String): Boolean {
        val nl = if (manifest.contains("\r\n")) "\r\n" else "\n"
        val binder = deviceBinder(manifest) ?: return false
        if (!binder.contains(displayBinding(nl)) || !manifest.contains(withdrawalBinding(nl))) return false
        val chargeBinder = manifest.substringAfter("action=\"${WidgetChargeContract.ACTION}\"", "")
            .substringBefore("</BroadcastBinder>", "")
        if (state(manifest) != State.V2 || !manifest.contains(CELL_REVISION) ||
            !manifest.contains(ART_REVISION) || !manifest.contains(BATTERY_REVISION) ||
            !chargeBinder.contains("<Variable name=\"hpChargeUntilSec\" type=\"int\" extra=\"${WidgetChargeContract.EXTRA_VALID_UNTIL_SEC}\" />") ||
            !chargeBinder.contains("<Trigger><FunctionCommand target=\"setDevicesInfo\" /></Trigger>") ||
            !manifest.contains("ifCondition=\"$ZERO_HEADSET\"") ||
            !manifest.contains("ifCondition=\"$ZERO_GAMEPAD\"")) return false
        for (slot in 0..3) {
            if (!manifest.contains("<Var name=\"hpIconBase$slot\" type=\"string\" expression=\"${iconForCell(slot)}\" />")) return false
            val icon = imageBlock(manifest, "device_icon_$slot") ?: return false
            if (!icon.contains("srcExp=\"@hpIconBase$slot\"")) return false
            if (!icon.contains("srcid=\"#device_type[$slot]\"") &&
                !icon.contains("srcid=\"int(#device_type[$slot])\"")) return false
            val phone = imageBlock(manifest, "chargeStatus_icon_multi_$slot") ?: return false
            if (!phone.contains("visibility=\"#chargeIcon_visibility**#is_phone_$slot\"")) return false
            val accessory = imageBlock(manifest, "hpChargeIcon_$slot") ?: return false
            if (!accessory.contains(boltForCell(slot)) || accessory.contains("Animation")) return false
        }
        return true
    }

    private fun outlineArtExpression(base: String): String =
        "ifelse(#__darkmode==0,'assets/$base.webp','assets/${base}_dark.webp')"

    fun isBatteryWidget(manifest: String): Boolean = manifest.contains(DATA_HINT)

    /**
     * 上一次 [patchManifest] 失败在哪个锚点上（"hits=N: <锚点前 60 字符>"）。
     *
     * 为什么要有：原来锚点对不上只返回 null，调用方只能记一行「这个尺寸/版本不支持」，
     * 到底是 0 次命中还是 2 次命中、命中哪一条，日志里永远查不到 —— 正是本项目反复踩的
     * 「静默失效」。只用于诊断，不参与判定。
     */
    @Volatile
    var lastFailedAnchor: String? = null
        private set

    /**
     * 返回改好的 manifest；锚点不全返回 null。
     *
     * **不是幂等的**：只接受**官方原包**（[State.NONE]）。已打过补丁的包直接返回 null ——
     * 否则 `</VariableBinders>` 这类锚点仍能命中一次，会在老补丁上再叠一份绑定。
     * 升级老补丁由调用方负责（从 `.bak_hyperpods` 官方备份重打）。
     */
    fun patchManifest(original: String): String? {
        lastFailedAnchor = null
        if (state(original) != State.NONE) {
            lastFailedAnchor = "input already patched (" + state(original) + ")"
            return null
        }
        val nl = if (original.contains("\r\n")) "\r\n" else "\n"
        var m = original

        fun rep(old: String, new: String): Boolean {
            val hits = m.split(old).size - 1
            if (hits != 1) {
                lastFailedAnchor = "hits=" + hits + ": " + old.take(60)
                return false
            }
            m = m.replace(old, new)
            return true
        }

        // 当前桌面 2×2 包写成 srcid="int(#device_type[n])"；旧包没有 int()。
        // 只替换 srcExp，srcid 原样保留。同一槽两种都在、或一种出现多次，就放弃。
        fun repIconSlot(i: Int): Boolean {
            val forms = listOf(
                "srcExp=\"@deviceIcon_multi\" srcid=\"#device_type[$i]\">" to
                    "srcExp=\"@hpIconBase$i\" srcid=\"#device_type[$i]\">",
                "srcExp=\"@deviceIcon_multi\" srcid=\"int(#device_type[$i])\">" to
                    "srcExp=\"@hpIconBase$i\" srcid=\"int(#device_type[$i])\">"
            )
            val hits = forms.map { (old, _) -> m.split(old).size - 1 }
            val chosen = hits.indexOf(1)
            if (chosen < 0 || hits.sum() != 1) {
                lastFailedAnchor = "hits=" + hits.joinToString("+") + ": icon slot " + i
                return false
            }
            val (old, newText) = forms[chosen]
            m = m.replace(old, newText)
            return true
        }

        val device = deviceBinder(original)
        if (device == null || device.indexOf(DEVICE_TRIGGER) != device.lastIndexOf(DEVICE_TRIGGER)) {
            lastFailedAnchor = "hits!=1: getDeviceBattery trigger"
            return null
        }
        if (!rep(device, device.replace(DEVICE_TRIGGER, displayBinding(nl)))) return null

        val binders = (
            "        <!-- HyperPods 补丁 " + MARKER + "：左耳 / 右耳 / 充电盒 充电位（App 发） -->" + nl +
            "        <!-- " + ART_REVISION + "：支持型号授权有效时显示线条图标，跟随系统深浅色 -->" + nl +
            "        <!-- " + BATTERY_REVISION + "：真实 0% 与充电位到期 -->" + nl +
            "        <BroadcastBinder action=\"" + WidgetChargeContract.ACTION + "\">" + nl +
            "            <Variable name=\"hpArtId\" type=\"int\" extra=\"" + WidgetChargeContract.EXTRA_ART_ID + "\" />" + nl +
            "            <Variable name=\"hpChargeL\" type=\"int\" extra=\"" + WidgetChargeContract.EXTRA_CHARGE_LEFT + "\" />" + nl +
            "            <Variable name=\"hpChargeR\" type=\"int\" extra=\"" + WidgetChargeContract.EXTRA_CHARGE_RIGHT + "\" />" + nl +
            "            <Variable name=\"hpChargeC\" type=\"int\" extra=\"" + WidgetChargeContract.EXTRA_CHARGE_CASE + "\" />" + nl +
            "            <Variable name=\"hpChargeUntilSec\" type=\"int\" extra=\"" + WidgetChargeContract.EXTRA_VALID_UNTIL_SEC + "\" />" + nl +
            "            <Trigger><FunctionCommand target=\"setDevicesInfo\" /></Trigger>" + nl +
            "        </BroadcastBinder>" + nl +
            withdrawalBinding(nl)
        )
        if (!rep("</VariableBinders>", binders + "</VariableBinders>")) return null

        val vars = buildString {
            append(nl + "    <!-- $CELL_REVISION: ownership follows actual ROM append order -->")
            append(nl + "    <Var name=\"hpDeviceKind\" type=\"number[]\" size=\"4\" const=\"true\" values=\"0,0,0,0\" />")
            for ((name, base) in listOf("hpBudBaseL" to "hpbud", "hpBudBaseR" to "hpbudr", "hpCaseBase" to "hpcase"))
                append(nl + "    <Var name=\"$name\" type=\"string\" expression=\"${outlineArtExpression(base)}\" />")
            for (i in 0..3) append(nl + "    <Var name=\"hpIconBase$i\" type=\"string\" expression=\"${iconForCell(i)}\" />")
        }
        if (!rep("</VariableBinders>", "</VariableBinders>" + vars)) return null

        // Pair each native device_type write with ownership at the same dynamic index.
        // Matching every expected append/clear branch is required before writing a package.
        val assignments = linkedMapOf(
            "3" to "ifelse(#hpHasHeadset,ifelse(#hpSlot0==1,2,1),0)",
            "4" to "0",
            "5" to "ifelse(#hpSlotG==1,2,ifelse(#hpSlotG==2,3,0))",
            "#wearableDeviceType" to "ifelse(#hpSlotW==1,2,ifelse(#hpSlotW==2,3,0))",
            "ifelse(#isShowMultiple==1,0,-1)" to "0",
            "-1" to "0"
        )
        for ((expectedType, kind) in assignments) {
            // Older 20153 hardcodes wearable type 1. Override only module-owned entries;
            // real wearables keep the ROM's original type and artwork.
            val type = if (expectedType == "#wearableDeviceType" &&
                !m.contains("expression=\"#wearableDeviceType\"")) "1" else expectedType
            val pattern = Regex("<VariableCommand name=\"device_type\" type=\"number\\[\\]\"\\s+index=\"#device_arr_cur_index\"\\s+expression=\"${Regex.escape(type)}\" />")
            val matches = pattern.findAll(m).toList()
            if (matches.size != 1) {
                lastFailedAnchor = "hits=${matches.size}: device_type append $type"
                return null
            }
            val old = matches.single().value
            val native = if (type == "1") old.replace("expression=\"1\"",
                "expression=\"ifelse(#hpSlotW!=0,3,1)\"") else old
            if (!rep(old, native + nl + "                <VariableCommand name=\"hpDeviceKind\" type=\"number[]\" index=\"#device_arr_cur_index\" expression=\"$kind\" />")) return null
        }
        for (i in 0..3) if (!repIconSlot(i)) return null
        // Only our explicitly owned slots admit zero. Stock ROM defaults of zero still mean
        // absent; changing every >0 into >=0 would create phantom headset/gamepad entries.
        if (!rep("ifCondition=\"#airpodDeviceLevel}0\"", "ifCondition=\"$ZERO_HEADSET\"")) return null
        if (!rep("ifCondition=\"#gamepadDeviceLevel}0\"", "ifCondition=\"$ZERO_GAMEPAD\"")) return null
        // Keep every stock phone animation: the phone can occupy any screen cell.
        // Accessory bolts use a separate, non-animated image with the same ROM geometry.
        for (slot in 0..3) {
            val block = imageBlock(m, "chargeStatus_icon_multi_$slot") ?: run {
                lastFailedAnchor = "charge icon slot $slot"; return null
            }
            val tag = block.substringBefore('>')
                .replace("name=\"chargeStatus_icon_multi_$slot\"", "name=\"hpChargeIcon_$slot\"")
                .replace("visibility=\"#chargeIcon_visibility**#is_phone_$slot\"", "visibility=\"${boltForCell(slot)}\"")
            if (!tag.contains(boltForCell(slot))) {
                lastFailedAnchor = "charge visibility slot $slot"; return null
            }
            if (!rep(block, block + nl + tag + " alpha=\"255\"></Image>")) return null
        }
        return m
    }

    private fun imageBlock(manifest: String, name: String): String? {
        val start = manifest.indexOf("<Image name=\"$name\"")
        if (start < 0) return null
        val close = manifest.indexOf("</Image>", start)
        val next = manifest.indexOf("<Image ", start + 6)
        if (close < 0 || (next >= 0 && next < close)) return null
        return manifest.substring(start, close + "</Image>".length)
    }
}
