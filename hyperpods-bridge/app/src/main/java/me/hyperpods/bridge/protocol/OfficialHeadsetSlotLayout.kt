package me.hyperpods.bridge.protocol

/**
 * 官方 2×2「电池」小组件的槽位分配。
 *
 * 三份读数齐全且无其它外设时，上排左/右耳，下排充电盒/手机。
 * 右耳借用手柄数据源（`gamingControllerBattery`），充电盒借用穿戴数据源（`wearableBattery`）。
 * 数据源不等于屏幕格：ROM 会跳过空来源，并在有摄影手柄等真实外设时重排。
 * [WidgetPatchSpec] 在实际追加设备时记录格归属。
 *
 * 三条底线：
 *  1. **不抢真设备**：系统真报了手表/手柄的槽一律不动；
 *  2. 只剩一个空槽时不硬塞两个（宁可少显示一个，也不编数据）；
 *  3. 0% 仍占自己的槽，只有未知 / 越界才当没有；MAML 补丁负责兼容零电量。
 */
object OfficialHeadsetSlotLayout {

    /** `wearableType` 里「耳机」的编号（MAML setDevicesInfo：3 = 耳机）。 */
    const val TYPE_EARPHONE = 3

    /** 某个槽里放的是谁 —— MAML 侧靠它选图标与闪电（不看 type，type 区分不了右耳和盒子）。 */
    enum class Kind(val code: Int) {
        NONE(0),
        RIGHT_EAR(1),
        CASE(2);

        companion object {
            fun of(code: Int): Kind = entries.firstOrNull { it.code == code } ?: NONE
        }
    }

    data class Slots(
        val headset: Int,
        val wearable: String?,
        val wearableType: Int,
        val gamepad: Int,
        /** 手柄数据源里是谁。 */
        val gameKind: Kind,
        /** 穿戴数据源里是谁。 */
        val wearKind: Kind,
        /**
         * 第一格画的是右耳。左耳有读数时第一格永远是左耳；只有左耳没有读数、右耳有读数时为 true。
         * 充电闪电和耳图标都要跟着这格里的那只耳，不能固定当成左耳。
         */
        val headsetIsRight: Boolean
    )

    fun resolve(
        left: Int,
        right: Int,
        caseBattery: Int,
        realWearable: String?,
        realWearableType: Int,
        realGamepad: Int
    ): Slots {
        val l = left.takeIf { it in 0..100 }
        val r = right.takeIf { it in 0..100 }
        val c = caseBattery.takeIf { it in 0..100 }
        // The stock provider uses zero for an absent gamepad. Only our AACP values above
        // distinguish a real zero reading; preserve the ROM's existing empty-slot contract.
        val freeGame = realGamepad !in 1..100
        // 「穿戴槽空着吗」只看**有没有值**：`wearableType` 可能是 -1（列缺失/NULL）或 0（未知类型），
        // 而那时 `wearableBattery` 里可能正躺着一块真手表的电量。原来要求 type > 0，
        // 于是 type 未知时把真手表判成空槽，右耳/盒子直接顶掉它（手表数据丢失 + 槽位图标错）。
        val freeWear = realWearable.isNullOrEmpty()

        // 上排第一格永远是「耳机」：左耳优先，没有左耳时放右耳。
        val headset = l ?: r ?: -1
        val headsetIsRight = l == null && r != null
        var gameKind = Kind.NONE
        var wearKind = Kind.NONE
        var gamepad = if (freeGame) -1 else realGamepad
        var wearable = if (freeWear) null else realWearable
        var wearableType = if (freeWear) -1 else realWearableType

        // 优先级：右耳（和左耳同一排）> 盒子。
        // 两个槽都空：右耳进手柄槽、盒子进穿戴槽 —— 就是「上排左/右、下排盒/手机」。
        val rightForSlot = if (l != null) r else null
        if (rightForSlot != null) {
            if (freeGame) {
                gamepad = rightForSlot
                gameKind = Kind.RIGHT_EAR
            } else if (freeWear) {
                wearable = rightForSlot.toString()
                wearableType = TYPE_EARPHONE
                wearKind = Kind.RIGHT_EAR
            }
        }
        if (c != null) {
            if (freeWear && wearKind == Kind.NONE) {
                wearable = c.toString()
                wearableType = TYPE_EARPHONE
                wearKind = Kind.CASE
            } else if (freeGame && gameKind == Kind.NONE) {
                gamepad = c
                gameKind = Kind.CASE
            }
        }
        return Slots(headset, wearable, wearableType, gamepad, gameKind, wearKind, headsetIsRight)
    }
}
