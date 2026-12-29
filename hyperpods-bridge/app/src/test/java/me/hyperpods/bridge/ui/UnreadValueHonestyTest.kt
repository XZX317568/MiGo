package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-unreadchoices1："读不到"不许显示成第 0 档 / 「关」/「已关闭」。 */
class UnreadValueHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/ui/" + rel).readText()

    /** 选项行：读不到显示「未读取」，不许回落到第 0 档。 */
    @Test
    fun anUnreadChoiceIsNotOptionZero() {
        val row = src("IosRow.kt")
        assertTrue("要有哨兵常量", row.contains("internal const val UNREAD_CHOICE = -1"))
        assertTrue("旧服务或读取失败仍保留未知哨兵", row.contains("HpControlBus.readForDisplay(UNREAD_CHOICE,"))
        for (key in listOf("stem_single", "stem_double", "stem_triple")) {
            assertTrue("快照缺失 $key 不能回落到第 0 档",
                row.contains("it.intValues[\"$key\"] ?: UNREAD_CHOICE"))
        }
        val choice = row.substringAfter("private fun syncValue() {")
            .substringAfter("Kind.CHOICE -> {").substringBefore("Kind.INFO ->")
        assertTrue("选项下标越界或未知都不能选择第 0 档", choice.contains("choiceLabels().getOrNull(index)"))
        assertTrue("读不到要显示未读取", choice.contains("?: context.getString(R.string.device_info_unread)"))
    }

    /** 开关始终保持真实开关形态，未知时用已有/默认态兜底，失败回弹保留写前值。 */
    @Test
    fun anUnreadSwitchKeepsRealToggleAndRevertsOnFailure() {
        val row = src("IosRow.kt")
        assertTrue(row.contains("private fun readBoolOrNull(): Boolean?"))
        assertTrue(row.contains("private fun readBoolFallback(): Boolean"))
        assertTrue("开关保持可见", row.contains("switchView?.visibility = View.VISIBLE"))
        assertTrue("不再用横杠/未读取替代开关", row.contains("unreadSwitchView?.visibility = View.GONE"))
        assertTrue("回弹用旧值", row.contains("readBoolOrNull() ?: !checked"))
    }

    /** 内联单选与单选页：读不到时谁都不勾。 */
    @Test
    fun noRowIsTickedWhileTheValueIsUnknown() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue(main.contains("current >= 0 && index == current"))
        assertTrue(main.contains("current >= 0 && i == current"))
    }

    /** 听力辅助副标题：未知态显示中性功能说明（不伪装已开启/已关闭），重连失败要提示。 */
    @Test
    fun theHearingRowAndReconnectTellTheTruth() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val hearing = main.substringAfter("private fun refreshHearingRow()")
            .substringBefore("private fun refreshVersionRow()")
        assertTrue(hearing.contains("setting.writeFailed -> R.string.setting_value_failed"))
        assertTrue(hearing.contains("on == true -> R.string.row_hearing_aid_sub_on"))
        assertTrue(hearing.contains("on == false -> R.string.row_hearing_aid_sub_off"))
        assertTrue(hearing.contains("else -> R.string.row_hearing_aid_switch_sub"))
        assertFalse("未知态不许回落成已关闭", hearing.contains("else -> R.string.row_hearing_aid_sub_off"))
        assertFalse("未知态不许回落成已开启", hearing.contains("else -> R.string.row_hearing_aid_sub_on"))
        val dispatch = main.substringAfter("private fun dispatchConnectionRequest()")
            .substringBefore("private fun completeConnectionDispatch")
        assertTrue("自动重连的结果必须交给完成处理", dispatch.contains("completeConnectionDispatch(runCatching { c.requestConnect() })"))
        val completion = main.substringAfter("private fun completeConnectionDispatch(result: Result<Int>)")
            .substringBefore("private fun openPairedAirPods()")
        assertTrue("异常和返回码都要处理", completion.contains("val code = result.getOrNull()"))
        assertTrue("只有成功码可以提前返回", Regex("""if \(code == 0\) \{\s*refresh\(\)\s*return\s*}""").containsMatchIn(completion))
        assertTrue("失败要结束等待", completion.contains("connectionRecovery.failed()"))
        assertTrue("调用异常要显示原因", completion.contains("if (code == null) getString(R.string.toast_generic_failed"))
        assertTrue("非零返回码要显示失败", completion.contains("else -> getString(R.string.toast_set_failed, code)"))
        assertTrue("失败信息留在连接页并提示", completion.contains("connectionModel.requestError = message") && completion.contains("toast(message)"))
    }

    /** MainActivity connects through its Binder exactly once; service startup is not a second intent. */
    @Test
    fun oneConnectionIntentHasOneDispatchPath() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertEquals(1, Regex("""\brequestConnect\(\)""").findAll(main).count())
        assertFalse("服务启动不再夹带第二次重连", main.contains("putExtra(\"request_connect\""))
        val dispatch = main.substringAfter("private fun dispatchConnectionRequest()")
            .substringBefore("protected open fun shouldShowBluetoothPermissionRationale")
        assertTrue(dispatch.indexOf("connectionRecovery.expire(") < dispatch.indexOf("takeForDispatch()"))
        assertTrue(dispatch.indexOf("takeForDispatch()") < dispatch.indexOf("c.requestConnect()"))
        assertTrue("失败要结束等待并留下重试入口", dispatch.contains("connectionRecovery.failed()"))
    }

    @Test
    fun aDeniedBluetoothPermissionHasARealSettingsRouteAndResumesOnReturn() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val recoveryView = src("ConnectionRecoveryView.kt")
        val strings = File(module(), "src/main/res/values/strings_connection_recovery.xml").readText()
        assertTrue(main.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(main.contains("connectAfterPermission && hasBluetoothPermissions()"))
        assertTrue(main.contains("BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS"))
        assertTrue(recoveryView.contains("R.string.connection_permission_open_settings"))
        assertTrue(strings.contains("connection_permission_open_settings"))
        assertTrue(strings.contains("connection_permission_settings_detail"))
    }

    /** Write-only BoolFeature toggles show their documented default; full-art hero hides labels. */
    @Test
    fun writeOnlyBoolTogglesUseDefaultsAndFullArtHeroHidesBadges() {
        val row = src("IosRow.kt")
        assertTrue("write-only BoolFeature switches must use the shared policy", row.contains("writeOnlySettings"))
        assertTrue("unknown write-only switches must use the fallback default",
            row.contains("val defaulted = observed == null && !identifying"))
        val features = File(module(), "src/main/java/me/hyperpods/bridge/protocol/ControlFeatures.kt").readText()
        assertTrue(features.contains("internal val writeOnlySettings"))
        for (id in listOf("auto_answer", "software_mute", "siri_multitone", "system_siri_message"))
            assertTrue("missing write-only id $id", features.contains("\"$id\""))
        val home = File(module(), "src/main/res/layout/page_home.xml").readText()
        for (id in listOf("heroLeftBadge", "heroRightBadge", "heroCaseBadge")) {
            val line = home.lines().single { it.contains("android:id=\"@+id/$id\"") }
            assertTrue("$id must start hidden for full-art builds", line.contains("android:visibility=\"gone\""))
        }
        assertTrue("public artwork mode still enables the labels",
            src("ModelHeroBinding.kt").contains("val badgeVisibility = if (publicArt) View.VISIBLE else View.GONE"))
    }
}
