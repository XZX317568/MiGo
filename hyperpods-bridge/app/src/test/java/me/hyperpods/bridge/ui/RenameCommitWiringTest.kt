package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 重命名页的**写入链**守卫（2026-10-20 审查 S1-1）。
 *
 * 缺陷原形：\`renderPage()\` 的顺序是
 *   ① \`buildPageView(entry)\` → 走 \`buildRenamePage\` 现搭输入框并赋给 \`renameInput\`
 *   ② \`bindPageViews(pageKey, view)\` → 无条件 \`renameInput = null\`（清掉了刚建的那个）
 *   ③ \`updateNavBar(...)\` → 这时才把「完成」接到 \`commitRename()\`
 * 于是 \`commitRename\` 每次读到的都是 null，\`newName.isEmpty()\` 恒真 → 静默 return：
 * **页面不关、名字不改、连提示都没有**，而按钮还是亮的。
 *
 * 本工程没有 androidTest / Robolectric（只有 junit），真实 \`EditText\` 行为无法在 JVM 里跑，
 * 所以这里钉的是**源码结构**而非行为 —— 与 \`ObsoleteHooksTest\` / \`WidgetSurfaceTest\` 同一手法。
 * 它能拦住"再把无条件置空写回去"，但拦不住"换个方式又清一次"；那要靠真机上点一次「完成」。
 */
class RenameCommitWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val main: String
        get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)

    /** 截一段函数体：从签名到下一个同级成员之前。 */
    private fun body(sig: String): String {
        val text = main
        val i = text.indexOf(sig)
        assertTrue("找不到 " + sig, i >= 0)
        val j = Regex("""(?m)^ {4}(?:///|/\*\*|@|private |internal |override |fun )""")
            .find(text, i + sig.length)?.range?.first ?: text.length
        return text.substring(i, j)
    }

    @Test
    fun bindPageViewsDoesNotWipeTheRenameInputOnTheRenamePage() {
        val b = body("private fun bindPageViews(pageKey: String, view: View) {")
        // 允许"按页条件清"，不允许"无条件清"。
        assertFalse(
            "bindPageViews 里不能无条件 renameInput = null（会清掉 buildRenamePage 刚建好的输入框）",
            Regex("""(?m)^\s*renameInput = null\s*$""").containsMatchIn(b) &&
                !b.contains("if (pageKey != PAGE_RENAME) renameInput = null")
        )
        assertTrue(
            "非重命名页仍要清（否则拿得住已 detach 的视图）",
            b.contains("if (pageKey != PAGE_RENAME) renameInput = null")
        )
    }

    @Test
    fun theRenamePageStillAssignsAndCommitsThroughThatField() {
        assertTrue("buildRenamePage 必须把输入框存进字段", main.contains("renameInput = input"))
        assertTrue("commitRename 必须读这个字段", main.contains("renameInput?.text"))
        assertTrue(
            "「完成」必须接到 commitRename",
            main.contains("onAction = { commitRename() }")
        )
    }

    @Test fun bothDonePathsUseTheSameTrimmedLengthLimitsBeforeWriting() {
        val validation = body("private fun renameNameSubmittable(text: CharSequence?): Boolean {")
        assertTrue(validation.contains("trim().orEmpty()"))
        assertTrue(validation.contains("name.length <= RENAME_MAX_CHARS"))
        assertTrue(validation.contains("size <= RENAME_MAX_BYTES"))
        val commit = body("private fun commitRename() {")
        assertTrue(commit.indexOf("if (!renameNameSubmittable(newName))") in
            0 until commit.indexOf("c.setExtendedConfigJson(ScopedRenameEdit("))
        assertTrue(commit.contains("renameInput?.error = getString(R.string.inject_rename_too_long)"))
        val replay = File(module(), "src/renderTest/java/me/hyperpods/bridge/ui/ActionSafetyRenderTest.kt").readText()
        assertTrue(replay.contains("fun anExistingNameOver32CharactersIsNotSubmittableFromEitherDoneButton("))
        assertTrue(replay.contains("fun aNameOver64Utf8BytesExplainsTheLimitWithoutCallingTheService("))
        assertTrue(replay.contains("fun theSameTrimmedLengthIsUsedForTheButtonAndTheActualRename("))
    }

    @Test fun renameKeepsItsKnownTargetAcrossRecreationWithoutRequiringAConnection() {
        assertTrue(main.contains("renameTargetAddress = savedInstanceState?.getString(\"hp_rename_target\")"))
        assertTrue(main.contains("outState.putString(\"hp_rename_target\", it)"))
        val build = body("private fun buildRenamePage(context: Context): View {")
        assertTrue(build.contains("if (renameTargetAddress == null)"))
        val commit = body("private fun commitRename() {")
        assertTrue(commit.indexOf("!currentAddress.equals(expectedAddress, ignoreCase = true)") in
            0 until commit.indexOf("ScopedRenameEdit(expectedAddress, current.sessionId, newName)"))
        assertFalse("改名不能回退到无目标写入", commit.contains("c.setDeviceName("))
        assertTrue("离线仍按原合同允许暂存", commit.contains("expectedAddress.isNotBlank() && currentAddress.isNotBlank()"))
        assertTrue(main.contains("if (pageKey != PAGE_RENAME) renameTargetAddress = null"))
        val replay = File(module(), "src/renderTest/java/me/hyperpods/bridge/ui/ActionSafetyRenderTest.kt").readText()
        for (name in listOf("aRenameDraftCannotBeAppliedToAnotherConnectedDeviceWithoutAStatePush",
            "aRestoredRenameDraftKeepsItsOriginalDeviceTarget", "aRenameDraftStillSavesLocallyAfterDisconnection",
            "aRenameDraftStillAppliesToTheSameAddressAfterReconnection",
            "reopeningRenameCapturesTheNewDeviceInsteadOfTheAbandonedDraftsTarget")) {
            assertTrue(name, replay.contains("fun $name("))
        }
    }

/**
     * 2026-10-20 审查 S2-13：均衡器的**写入必须挂在 onBandCommitted**，不能挂在 onBandChanged。
     *
     * onBandChanged 每个整数台阶回调一次，而 MainActivity.writeEq 每次要打约 7 次主线程同步 Binder；
     * 一次全幅拖动 ≈ 700 次跨进程往返 —— 这正是同页强度滑杆早就用"松手才写"修过的病，
     * EQ 当初漏了。本工程没有 Robolectric，真实触摸跑不了，所以这条钉源码结构。
     */
    @Test
    fun eqWritesAreAttachedToTheCommittedCallbackNotThePerStepOne() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("必须存在 onBandCommitted 的接线", main.contains("onBandCommitted = { low, mid, high ->"))
        assertFalse(
            "写入不得再挂在每台阶的 onBandChanged 上（那会退化成 7×Binder/台阶）",
            Regex("""onBandChanged = \{ low, mid, high ->\s*if \(writeEq""").containsMatchIn(main)
        )
        val graph = File(module(), "src/main/java/me/hyperpods/bridge/ui/IosEqGraph.kt").readText()
        assertTrue("曲线组件必须暴露 onBandCommitted", graph.contains("var onBandCommitted:"))
        assertTrue("抬手必须提交最终值", graph.contains("shouldSubmitOnRelease("))
        assertTrue("节流判据必须来自纯逻辑类", graph.contains("EqWriteThrottle()"))
    }

    @Test
    fun theRenamePageIsRenderedThroughTheBuilderBeforeBindPageViews() {
        // 顺序才是本 bug 的根：builder 在前、bindPageViews 在后，后者不许把前者的产物清掉。
        val text = main
        val render = text.indexOf("private fun renderPage(forward: Boolean, animate: Boolean) {")
        assertTrue(render >= 0)
        val build = text.indexOf("buildPageView(entry)", render)
        val bind = text.indexOf("bindPageViews(entry.key, view)", render)
        assertTrue("renderPage 里应当先 build 再 bind", build in 0 until bind)
    }
}
