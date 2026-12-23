package me.hyperpods.bridge.xposed

/**
 * 深色模式下偏好列表偶发发白的判定。
 *
 * 健康卡片是不透明的 `#242424`。发病时列表上会多一层近白、透明度约 0.26 的蒙层：
 * 黑底被盖成 `#434343`，卡片还在时被盖成 `#5e5e5e`。浅色模式不处理。
 */
internal object ListWashPolicy {
    const val HEALTHY_CARD = 0xFF242424.toInt()
    private const val WASHED_GAP = 0xFF434343.toInt()
    private const val WASHED_CARD = 0xFF5E5E5E.toInt()
    private const val MIN_WHITE = 0xF0
    private const val MIN_ALPHA = 0.15f
    private const val MAX_ALPHA = 0.45f

    enum class Action { NONE, REMOVE, RESTORE }

    fun action(night: Boolean, argb: Int): Action {
        if (!night) return Action.NONE
        if (isWashLayer(argb)) return Action.REMOVE
        if (restoredCard(night = true, argb) != null) return Action.RESTORE
        return Action.NONE
    }

    /** 近白，且整像素透明度落在 0.15..0.45。不透明白不是这层蒙层。 */
    fun isWashLayer(argb: Int): Boolean {
        val alpha = ((argb ushr 24) and 0xFF) / 255f
        if (alpha !in MIN_ALPHA..MAX_ALPHA) return false
        val red = (argb ushr 16) and 0xFF
        val green = (argb ushr 8) and 0xFF
        val blue = argb and 0xFF
        return red >= MIN_WHITE && green >= MIN_WHITE && blue >= MIN_WHITE
    }

    /** 只有夜间、且颜色正好是两种发病结果时，才改回健康卡片色。 */
    fun restoredCard(night: Boolean, argb: Int): Int? {
        if (!night || (argb ushr 24) != 0xFF) return null
        return when (argb) {
            WASHED_GAP, WASHED_CARD -> HEALTHY_CARD
            else -> null
        }
    }

    fun alphaNumerator(argb: Int): Int = (argb ushr 24) and 0xFF
}
