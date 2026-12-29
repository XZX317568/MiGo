package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class HoldPickerGuardTest {
    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeGestureEditors.kt")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        error("source missing")
    }
    @Test fun readMaskRequiresCurrentFactsAndRechecksOpening() {
        val text = source()
        val read = text.substringAfter("private fun readLongPressMask(")
            .substringBefore("private fun supportedHoldMask(")
        assertTrue(read.contains("host.settingValues() ?: return null"))
        assertTrue(read.contains("SharedListeningMaskSnapshot.from(values.snapshot)?.mask ?: return null"))
        assertTrue(read.contains("HoldCycleOffPolicy.allowed("))
        assertTrue(read.contains("LongPressMaskPolicy.gate"))
        assertFalse("默认关闭不能冒充本次耳机确认", read.contains("c.getToggle("))
        assertFalse("未知掩码不能冒充已读取的零", read.contains("return 0") || read.contains("getOrDefault(0)"))
        val supported = text.substringAfter("private fun supportedHoldMask(")
            .substringBefore("fun showControlsGesturesHub(")
        assertTrue(supported.contains("if (!c.isConnected) return@runCatching 0"))
        assertTrue(supported.contains("AirPodsModels.of(c.modelNumber)"))
        assertTrue(supported.contains("model.listeningModeMask()"))
        assertTrue(supported.contains("getOrDefault(0)"))
        val picker = text.substringAfter("fun showHoldModesPicker(")
            .substringBefore("private fun applyListeningModes(")
        val unreadGuard = picker.indexOf("readLongPressMask(c) ?: run {")
        val checkboxes = picker.indexOf("val checked = BooleanArray")
        assertTrue("未读取时转入完整选择流程，不能制造默认勾选", unreadGuard >= 0 && checkboxes > unreadGuard)
        assertTrue(picker.substring(unreadGuard, checkboxes).contains("showExplicitHoldModes"))
        assertTrue(picker.substring(unreadGuard, checkboxes).contains("return"))
        assertTrue("确认前重新检查其他设备有没有改过", picker.contains("if (currentMask != mask || currentOpening != opening)"))
        assertTrue(picker.contains("SharedListeningMaskSnapshot.from(currentSnapshot)"))
        assertFalse(read.contains("0x0E // default"))
    }

    @Test fun anUnreadPermissionCannotAddOffToTheHoldCycle() {
        val text = source()
        val explicit = text.substringAfter("private fun showExplicitHoldModes(")
            .substringBefore("private fun applyListeningModes(")
        val writer = text.substringAfter("private fun applyListeningModes(")
            .substringBefore("private fun finishGesture(")
        assertTrue(explicit.contains("val allowOff = offAllowedNow()"))
        assertTrue(explicit.contains("it.second != BIT_OFF || allowOff"))
        assertTrue(writer.contains("val allowOff = offAllowedNow()"))
        assertTrue(writer.contains("LongPressMaskPolicy.gate("))
        assertFalse(text.contains("booleanValue(\"allow_off\") ?: true"))
    }
    @Test fun maskPickerFiltersOptionsAndDoesNotRewriteAction() {
        val text = source()
        val picker = text.substring(text.indexOf("fun showHoldModesPicker("), text.indexOf("private fun applyListeningModes("))
        assertTrue(picker.contains(".filter { supported and it.second != 0 && (it.second != BIT_OFF || allowOff) }"))
        assertTrue(picker.contains("applyListeningModes(ctx, screen, c, modeMask, opening)"))
        assertTrue("长按切换模式选择器必须显示至少选 2 项提示", picker.contains("hold_modes_minimum"))
        val writer = text.substringAfter("private fun applyListeningModes(").substringBefore("private fun finishGesture(")
        assertTrue(writer.contains("SharedListeningMaskEditCodec.encode(opening.edit(effective))"))
        assertTrue(writer.indexOf("LongPressMaskPolicy.isUsable") in 0 until writer.indexOf("c.setExtendedConfigJson"))
        assertFalse(writer.contains("setPressHold") || writer.contains("c.setLongPressNoiseModes("))
        assertFalse(writer.contains("BIT_TRANS or BIT_ADAPTIVE or BIT_ANC"))
    }

    @Test fun stemPressNeverFabricatesPlayPauseForUnknownOrFailure() {
        val text = source()
        val read = text.substringAfter("private fun readStemPress(").substringBefore("private fun readLongPressMask(")
        assertFalse("不得把未知 -1 夹紧为 0（播放/暂停）", read.contains("coerceIn(0, STEM_CYCLE)"))
        assertTrue("越界或未知必须保持 -1", read.contains("takeIf { it in 0..STEM_CYCLE } ?: -1"))
        assertEquals("未读取", stemActionLabel(-1))
        assertEquals("未读取", stemActionLabel(99))
        assertEquals("播放/暂停", stemActionLabel(0))
    }
}
