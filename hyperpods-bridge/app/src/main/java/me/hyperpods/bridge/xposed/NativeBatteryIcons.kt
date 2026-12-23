package me.hyperpods.bridge.xposed

import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import java.util.WeakHashMap

/** Reuses the plugin's actual image slots and drawable resources, without adding any views. */
internal class NativeBatteryIcons {
    /**
     * `drawable` 只存**弱引用**：`ImageView.setImageDrawable` 会把该 drawable 的 callback 设成这个
     * view（value→drawable→key 强可达），WeakHashMap 就永远回收不了 —— 卡片每重建一次就漏一份
     * 图标 drawable 及其父链。
     */
    private data class Applied(
        val resource: Int,
        val drawable: java.lang.ref.WeakReference<Drawable>?,
        /**
         * 首次接管前宿主自己画的那张图（还原用）。
         *
         * 这里**故意**持有强引用：弱引用会在我们换掉图标后立刻被回收，需要还原时就拿不到了。
         * 生命周期有界 —— [clear] 在 `releasePage` 里调用，卡片走了就一起放掉。
         */
        val original: Drawable? = null
    )
    private val applied = WeakHashMap<ImageView, Applied>()
    private var ids: Class<*>? = null
    private var drawables: Class<*>? = null
    private val idValueCache = HashMap<String, Int>()
    private val drawableValueCache = HashMap<String, Int>()

    private fun resolveIntField(clazz: Class<*>, cache: HashMap<String, Int>, name: String): Int {
        cache[name]?.let { return it }
        val value = runCatching { clazz.getField(name).getInt(null) }.getOrDefault(0)
        cache[name] = value
        return value
    }

    /**
     * 上一次 [apply] 里**真的换了图**的槽数（不含"本来就对"的槽）。
     *
     * 返回值把"已经是对的"也算进去（失败判据要它，见下方 `painted ||` 那行），所以调用方
     * 不能拿返回值决定要不要打日志：稳态下它恒等于已知槽数，2026-10-27 真机实测每 200 ms 一行
     * `updated=2`、43 秒 213 行（`final-acceptance-20261027-qs1/logcat.txt`），一半还进了 LSPosed 持久日志。
     */
    var lastRepainted = 0
        private set

    fun apply(root: View, loader: ClassLoader, levels: IntArray, charging: BooleanArray): Int {
        lastRepainted = 0
        val idClass = ids ?: Class.forName("plugin.settings.java.R\$id", false, loader).also {
            ids = it; idValueCache.clear()
        }
        val drawableClass = drawables ?: Class.forName("plugin.settings.java.R\$drawable", false, loader).also {
            drawables = it; drawableValueCache.clear()
        }
        var count = 0
        for ((slot, name) in SLOT_NAMES.withIndex()) {
            // 电量未知（-1）时**不要动宿主当前的图标**：策略层会把未知电平画成满格 battery100，
            // 那既和旁边「-」的文本自相矛盾，也会把宿主/上一会话画的真实图标盖掉。
            if (levels[slot] !in 0..100) {
                // 这一槽变"未知"（单耳入盒 / 断开）：把我们画过的图标**还原成宿主原来那张**。
                // 原来只是 continue，于是图标停在上一次的旧数值 —— 卡片上图标"有电"、文本「-」，自相矛盾。
                restoreSlot(root, idClass, name)
                continue
            }
            // 三个槽各自兜住：资源名/字段名缺失（宿主换档、某个 *_charge 不在 R$drawable）时
            // 原来会裸抛穿出整个 apply —— 排在它前面的槽已经改了、后面的槽这一轮及以后都画不上。
            val resource = runCatching {
                val id = resolveIntField(idClass, idValueCache, name)
                if (id == 0) return@runCatching null
                val view = root.findViewById<View>(id) as? ImageView ?: return@runCatching null
                val named = NativeBatteryIconPolicy.drawableName(levels[slot], charging[slot])
                // 缺 `_charge` 那档就退回同名非充电资源，至少数值是对的。
                val res = resolveIntField(drawableClass, drawableValueCache, named).takeIf { it != 0 }
                    ?: resolveIntField(drawableClass, drawableValueCache, named.removeSuffix("_charge")).takeIf { it != 0 }
                    ?: return@runCatching null
                view to res
            }.getOrNull() ?: continue
            val (view, res) = resource
            // **「已经是对的」也要算这一槽画好了**：真机日志实测（2026-10-22）
            // 稳态时 `applyResource` 返回 false（没有要改的），`apply()` 于是返回 0，
            // 上一层的 `noteIconFailure("only 0/2 slots painted")` 便把一个**正常稳态**记成失败 ——
            // 日志里紧挨着 `updated=2` 打出 `only 0/2 slots painted`，自相矛盾。
            val painted = applyResource(view, res)
            if (painted) lastRepainted++
            if (painted || applied[view]?.resource == res) count++
        }
        return count
    }

    internal fun applyResource(view: ImageView, resource: Int): Boolean {
        val previous = applied[view]
        if (previous?.resource == resource && previous.drawable?.get() === view.drawable) return false
        // 第一次接管这一槽时把宿主的原图记下来，供"读数未知"时还原。
        val original = previous?.original ?: view.drawable
        // Resolve through the plugin view, not the Settings decor's resources (different packages).
        val drawable = view.resources.getDrawable(resource, view.context.theme)
        view.setImageDrawable(drawable)
        applied[view] = Applied(resource, java.lang.ref.WeakReference(drawable), original)
        return true
    }

    /** 把这一槽还原成宿主原本的图标（只对我们画过的那张负责）。 */
    private fun restoreSlot(root: View, idClass: Class<*>, name: String) {
        runCatching {
            val id = resolveIntField(idClass, idValueCache, name)
            if (id == 0) return
            val view = root.findViewById<View>(id) as? ImageView ?: return
            val previous = applied.remove(view) ?: return
            view.setImageDrawable(previous.original)
        }
    }

    fun clear() {
        applied.clear()
        ids = null
        drawables = null
        idValueCache.clear()
        drawableValueCache.clear()
        lastRepainted = 0
    }

    private companion object {
        val SLOT_NAMES = arrayOf("imageLeftBattery", "imageRightBattery", "imageBoxBattery")
    }
}
