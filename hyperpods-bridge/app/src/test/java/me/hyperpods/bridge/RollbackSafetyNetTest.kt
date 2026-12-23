package me.hyperpods.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回退安全网的**守卫**（OI-C7，2026-10-23）。
 *
 * 为什么值得一个测试：本项目**不 commit**（用户 2026-10-01 既定决定），唯一退路是
 * 「归档 APK + 源码快照 + 台账」三件套。而这三件套此前**从未被演练过** ——
 * 2026-10-23 第一次真演练（`docs/rollback-drill-2026-10-23.md`）就查出：
 * 文档指定的回退版 `20261001-deadcode-removed` **没有源码快照**
 * （快照机制 2026-10-05 才有），也就是说「回退到那一版」只能装回 APK、回不到源码。
 *
 * 这个测试钉住两件事：
 *  1. 自检脚本 `tools/check-recovery.ps1` 存在，且**接在门禁 verify.ps1 里**
 *     （只写脚本不接门禁 = 下次还是会悄悄退回去）；
 *  2. 它区分「已声明的历史缺口」与「没人发现的洞」—— 否则补台账就会把 FAIL 变成静默 WARN。
 *
 * 归档目录 / docs 都在模块之外，干净检出时不存在：那就跳过，不当成失败。
 */
class RollbackSafetyNetTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    /** 仓库根（tools/ 与 app/ 的共同父目录）。模块目录是 <root>/app，往上再找一层。 */
    private fun repoRoot(): File {
        val mod = module()
        return mod.parentFile ?: mod
    }

    private fun docs(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(File(dir, "docs"), "open-items.md")
            if (candidate.isFile) return File(dir, "docs")
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun theRecoveryCheckerExistsAndIsWiredIntoTheGate() {
        org.junit.Assume.assumeTrue(File(repoRoot(), "tools/check-recovery.ps1").isFile)
        val checker = File(repoRoot(), "tools/check-recovery.ps1")
        assertTrue("回退自检脚本必须存在：" + checker.path, checker.isFile)
        val src = checker.readText()
        // 2026-12-22 主人拍板：只管 update2 起的新版本，三样缺一样就判红；更早的旧记录不读。
        assertTrue("严格期起点默认是 update2", src.contains("[string]\$StrictFrom = '20261221-update2'"))
        assertTrue("要报缺安装包", src.contains("缺安装包"))
        assertTrue("要报缺源码快照", src.contains("缺源码快照"))
        assertTrue("要报缺台账行", src.contains("缺台账行"))
        assertTrue("删掉起点行不能让检查变绿", src.contains("找不到严格期起点"))
        assertTrue("严格期不许再用「（未生成）」声明没有快照", src.contains("严格期不允许"))
        assertTrue("回退版改由台账旁的指针文件指定", src.contains("rollback-baseline.md"))
        assertFalse("不再从归档里的 README 解析回退版", src.contains("README-交付说明.md'"))
        // 2026-10-23 踩到：判据写成「当前 BUILD_MARK」时，每开一批新标记门禁必然红一次 ——
        // check-recovery 接在 verify.ps1 里，而 verify 跑在 deliver.ps1 之前，新标记那时当然还没归档。
        assertFalse("不许拿当前源码标记当判据", src.contains("FeatureUiInjector.kt"))

        val gate = File(repoRoot(), "tools/verify.ps1").readText()
        assertTrue("自检必须接在门禁里（只写脚本不接门禁等于没做）", gate.contains("check-recovery.ps1"))
        assertTrue("自检失败必须让门禁失败", gate.contains("回退安全网有缺口"))
        val contracts = File(repoRoot(), "tools/check-delivery-contracts.ps1").readText()
        assertTrue("缺件判红要有真实夹具回归，并接在门禁的契约检查里",
            contracts.contains("test-check-recovery.ps1") && File(repoRoot(), "tools/test-check-recovery.ps1").isFile)
    }

    /**
     * 旧记录只是「不再核对」，不是删掉：update2 之前的 §7 行必须原样留在台账里。
     * 回退版指针要指向 about4，并写明它的快照是事后补存的。
     */
    @Test
    fun oldLedgerRowsStayAndRollbackPointsAtAbout4() {
        val dir = docs() ?: return
        val ledger = File(dir, "builds.md")
        if (!ledger.isFile) return
        val lines = ledger.readLines()
        val sec7 = lines.indexOfFirst { it.startsWith("## 7.") }
        assertTrue("台账要有 §7", sec7 >= 0)
        val marks = lines.drop(sec7 + 1)
            .mapNotNull { Regex("^\\|\\s*`([0-9A-Za-z\\-]+)`\\s*\\|").find(it)?.groupValues?.get(1) }
        val start = marks.indexOf("20261221-update2")
        assertTrue("严格期起点 update2 必须在台账里有行", start >= 0)
        // 558 行旧记录 + 1 行 about4 回退版补录；少一行就是有人删了旧记录
        assertTrue("update2 之前的旧记录不许删：现有 " + start + " 行", start >= 559)
        assertTrue("第一行旧记录仍在", marks.first() == "20261005-attlog")
        assertTrue("原指定回退版的旧记录仍在", marks.contains("20261026-localfix1"))

        val pointer = File(dir, "rollback-baseline.md")
        assertTrue("回退版指针文件必须存在：" + pointer.path, pointer.isFile)
        val text = pointer.readText()
        assertTrue("回退版指向 about4", text.contains("回退版：`20261221-about4`"))
        assertTrue("要写明 about4 快照是事后补存", text.contains("快照来源：") && text.contains("事后补存"))
    }

    /**
     * 演练文档要写清「恢复出来能不能构建」这个**结论**，而不只是「演练过了」。
     * 2026-10-23 实测：恢复出的源码能构建，字节数与归档 APK 完全一致（999 条目逐条一致），
     * 但 **SHA256 不同** —— 所以回退判据不能用 SHA。
     */
    @Test
    fun theDrillRecordStatesWhatWasActuallyProven() {
        val dir = docs() ?: return
        val drill = File(dir.parentFile, "hyperpods-bridge/docs/rollback-drill-2026-10-23.md")
        if (!drill.isFile) return
        val text = drill.readText()
        assertTrue("要记录恢复后能构建", text.contains("构建"))
        assertTrue("要说明 SHA 不同是预期（台账早就记着同源码重建得到不同字节）",
            text.contains("SHA256") && text.contains("不同"))
        assertTrue("要写清回退判据不是 SHA", text.contains("条目清单"))
        assertTrue("要记录 local.properties 不在快照里", text.contains("local.properties"))
        assertTrue("要记录反斜杠转义这个坑", text.contains("转义"))
    }

    /**
     * 台账里声明「没有源码快照」的行必须**真的**没有快照。
     * 反过来（有快照却声明没有）会让人白白以为那版回不去。
     */
    @Test
    fun declaredSnapshotGapsAreReal() {
        val dir = docs() ?: return
        val archive = File(dir.parentFile?.parentFile ?: return, "hyperpods-recovery/src")
        if (!archive.isDirectory) return
        val declared = File(dir, "builds.md").readLines()
            .filter { it.contains("（未生成）") }
            .mapNotNull { Regex("^\\|\\s*`([0-9A-Za-z\\-]+)`").find(it)?.groupValues?.get(1) }
        for (mark in declared) {
            assertFalse(
                "台账声明 " + mark + " 没有快照，但归档里其实有 —— 声明过时了，删掉它",
                File(archive, mark + ".zip").isFile
            )
        }
    }
}
