package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 滑杆**观感守卫**（2026-10-19 用户口径）。
 *
 * 用户在均衡器截图里指着三条绿线说：「这些滑杆怎么不是系统原生的那个滑杆，蓝色的那个，
 * 我看到其他地方也是这个绿色的滑杆，帮我换一下」。
 *
 * 起因是 2026-10-10 把滑杆改回「平台 SeekBar 默认外观」：默认外观取主题的
 * `colorControlActivated`，真机上落到 Material 的 teal（绿细线），和宿主「音频与路径 /
 * 自适应音频强度」那根蓝色 MIUIX 滑杆完全两回事。
 *
 * 现在的做法是照抄宿主：控件取 `miuix.androidbasewidget.widget.SeekBar`，
 * 样式取主题里的 `seekBarPreferenceInternalTheme`（= `@style/Widget.SeekBar.Thumb.DayNight`），
 * 再把 `android:progressDrawable` / `android:thumb` 装到控件上。颜色全部来自宿主资源。
 * 这个测试钉住"别再退回平台默认外观"。
 */
class SeekBarStyleTest {

    private fun injectorSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeDialogFactory.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("NativeDialogFactory.kt not found")
    }

    @Test
    fun `seek bar copies the host style instead of the platform default`() {
        val text = injectorSource()
        assertTrue(
            "滑杆控件要跟宿主一致（MIUIX SeekBar）",
            text.contains("miuix.androidbasewidget.widget.SeekBar")
        )
        assertTrue(
            "样式要用 MIUIX 自己的 seekBarStyle 属性做 defStyleAttr（平台的同名属性 id 对不上，会渲染成空块）",
            text.contains("miuixResId(ctx, \"seekBarStyle\", \"attr\")")
        )
        assertTrue(
            "构造必须走带 defStyleAttr 的 3 参构造器",
            text.contains("Int::class.javaPrimitiveType")
        )
        assertTrue(
            "平台兜底要套宿主的轨道/滑块 drawable，否则落回主题 accent（绿）",
            text.contains("android.R.attr.progressDrawable") &&
                text.contains("android.R.attr.thumb")
        )
        assertTrue(
            "平台兜底必须清掉主题 tint，不然 accent 会把颜色染回去",
            text.contains("bar.progressTintList = null") &&
                text.contains("bar.thumbTintList = null")
        )
        assertTrue(
            "样式没套上时要有自检，别交一个空滑杆出去",
            text.contains("thumb=${'$'}{bar.thumb != null}")
        )
    }

    @Test
    fun `progress fill is clipped at the thumb`() {
        val text = injectorSource()
        // 宿主的填充层是裸 shape、不吃 level：不补 ClipDrawable 就会整条涂蓝
        // （真机 silk14 现象，用户：「右边怎么也是蓝的」）
        assertTrue("填充层必须补 clip", text.contains("clipSeekBarFill("))
        assertTrue(
            "裁剪要按 level 从左往右",
            text.contains("android.graphics.drawable.ClipDrawable(") &&
                text.contains("ClipDrawable.HORIZONTAL")
        )
        assertTrue(
            "改图层前要 mutate，否则污染共享的宿主资源",
            text.contains("ld.mutate()")
        )
    }

    @Test
    fun `no bare seek bar is handed to the dialogs`() {
        val text = injectorSource()
        assertFalse(
            "不得再回到「newSeekBar 直接返回平台 SeekBar」",
            text.contains("private fun newSeekBar(ctx: Context): SeekBar = SeekBar(ctx)")
        )
        assertTrue("newSeekBar 要先试宿主控件", text.contains("val host = hostSeekBar(ctx)"))
        assertTrue("平台兜底才套样式", text.contains("styleSeekBarLikeHost(ctx, bar)"))
        assertTrue("且必须留蓝色兜底", text.contains("tintSeekBarBlue(bar)"))
    }
}
