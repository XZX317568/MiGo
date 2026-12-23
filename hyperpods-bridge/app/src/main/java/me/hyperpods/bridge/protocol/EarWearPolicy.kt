package me.hyperpods.bridge.protocol

/**
 * 入耳检测的判据（纯逻辑，可单测）。
 *
 * 暂停和恢复按苹果自动佩戴检测：
 *
 * - 正在听的时候，摘下一只就暂停。只剩一只时，摘掉这一只也暂停。
 * - 仍有一只戴着时，放回另一只可恢复我们暂停的播放。无人佩戴后不保留自动恢复权限。
 * - 用户自己点了继续之后，在下一次真的戴上之前不再自动暂停。
 *
 * 这副耳机的传感器会说谎，先翻译成苹果说的「在耳」再交给上面的沿：
 *
 * 1. 盒子里也会报 `0x00`。在充电，或这只在 `0x00` 时见过充电，都不算戴上。
 *    充电位闪灭、原始值仍是 `0x00`，锁住，直到原始值离开 `0x00`。
 * 2. 还没收到过这只耳机的电量时，充电位是未知，不是「没在充电」。这时的 `0x00` 不算戴上。
 * 3. 未上锁、电量已知、且不在充电的 `0x00`，要连续 [WORN_DWELL_MS] 才算戴上。单包不算。
 *    离开是立刻的：原始值不是 `0x00`，或开始充电，稳定戴上马上失效。
 *
 * 瞬时 [inEar] 只用来判断「是不是刚放回来」，好取消还没发出的暂停。
 * 降噪回读和空闲重连看稳定戴上，不看这一下。
 */
internal object EarWearPolicy {

    /** 摘下到真正发出暂停之间等多久；这段里放回来就取消。 */
    const val DEBOUNCE_MS = 250L

    /** 未上锁的 `0x00` 且不在充电，要连续这么久才算戴上。单包 `0x00` 不算。 */
    const val WORN_DWELL_MS = 400L

    /** 先给摘下暂停留出执行余量，再释放媒体路径；与暂停窗口一起维护。 */
    const val OUTPUT_RELEASE_DELAY_MS = DEBOUNCE_MS + 250L

    enum class Action { PAUSE, RESUME, NONE }

    /**
     * 一只耳机的佩戴状态。`raw == null` 表示还没收到过入耳包，充电位不能拿来猜。
     *
     * @param caseLatched 在 `raw == 0x00` 时见过充电。锁住期间充电位灭掉也不算戴上，
     * 直到原始值离开 `0x00`。
     * @param candidateSinceMs 当前这段「未上锁的 0x00 且不在充电」从何时开始。空表示不是候选。
     */
    data class Bud(
        val raw: Byte? = null,
        val caseLatched: Boolean = false,
        val candidateSinceMs: Long? = null,
        val worn: Boolean = false,
    )

    /**
     * 瞬时在耳。只给「放回来就取消还没发出的暂停」用。
     *
     * @param rawStatus `0x00` = 在耳内，其它（`0x01` 过渡 / `0x02` 离耳）= 不在
     * @param charging 该耳是否在充电（在盒里）
     */
    fun inEar(rawStatus: Byte, charging: Boolean): Boolean =
        rawStatus == 0x00.toByte() && !charging

    /** Current-session charging proves case presence even when the wear byte is absent/FF. */
    fun confirmedOut(bud: Bud, charging: Boolean = false): Boolean =
        charging || bud.raw == 0x01.toByte() || bud.raw == 0x02.toByte() || bud.caseLatched

    /** 这一包会结束当前的「在耳」连续段：离开 `0x00`，或者开始充电。 */
    fun endingStreak(raw: Byte, charging: Boolean): Boolean =
        raw != 0x00.toByte() || charging

    /**
     * 上一包还在 `0x00`，这一包才把它结束。
     * 本来就是 `0x02` 的那只再报一次 `0x02`，不是新的摘下。
     */
    fun streakEnding(prev: Bud, raw: Byte, charging: Boolean): Boolean =
        prev.raw == 0x00.toByte() && endingStreak(raw, charging)

    /**
     * 到 [nowMs] 为止算不算已经稳定戴上。旗标还没抬起来时，一段够长的候选也算。
     * 入耳包往往只在变化时来，不能干等下一包 `0x00`。
     */
    fun wornNow(bud: Bud, nowMs: Long): Boolean {
        if (bud.worn) return true
        val since = bud.candidateSinceMs ?: return false
        if (bud.caseLatched || bud.raw != 0x00.toByte()) return false
        return nowMs - since >= WORN_DWELL_MS
    }

    /**
     * 变化前这只算不算戴着。
     *
     * 连续段还在继续时只用旗标，否则「刚满确认窗口」的这包 0→1 会被自己吃掉。
     * 有一只这一包才离开时，另一只已经待满但旗标还没抬的也要算进「变化前」，
     * 否则同一包里「一只摘下、另一只刚好满时」会变成 1→1，暂停发不出去。
     */
    fun wornForEdge(bud: Bud, nowMs: Long, countLatent: Boolean): Boolean =
        if (countLatent) wornNow(bud, nowMs) else bud.worn

    /**
     * @param prevWorn 上一次稳定戴上的只数
     * @param worn 这一次稳定戴上的只数
     */
    fun action(prevWorn: Int, worn: Int): Action = when {
        worn < prevWorn -> Action.PAUSE
        worn > prevWorn -> Action.RESUME
        else -> Action.NONE
    }

    /** 用户已经点了继续时，不再因为摘下暂停。恢复不受这道闩影响。 */
    fun mediaAction(prevWorn: Int, worn: Int, userHoldingPlayback: Boolean): Action {
        val decided = action(prevWorn, worn)
        if (userHoldingPlayback && decided == Action.PAUSE) return Action.NONE
        return decided
    }

    /** 用户继续优先；保留在耳里的那只不会解锁，只有新的稳定戴上沿才解锁。 */
    fun nextHold(held: Boolean, woreAgain: Boolean, userResumed: Boolean): Boolean {
        if (userResumed) return true
        if (woreAgain) return false
        return held
    }

    /**
     * 播放从停到开，且不是我们自己刚发出的播放键。
     * [wasActive] 为 true 表示这不是上升沿，忽略。
     */
    fun userResumedPlayback(
        pausedByUs: Boolean,
        musicActive: Boolean,
        wasActive: Boolean?,
        fromOurKey: Boolean,
    ): Boolean = pausedByUs && musicActive && wasActive != true && !fromOurKey

    /**
     * 还没记成稳定戴上的瞬时在耳，说明这只刚放回来。它能取消在途暂停。
     * 已经稳定戴着的那只不算「放回来」，否则摘下一只时，留在耳朵里的那只会把暂停取消掉。
     * 盒子里上了锁的 `0x00` 也不算。
     */
    fun cancelsPendingPause(inEar: Boolean, bud: Bud): Boolean =
        inEar && !bud.caseLatched && !bud.worn

    /**
     * @param chargingKnown 这只耳机已经有过一次有效电量。未知时 `charging == false`
     * 只是缺省值，不能把它当成「没在充电所以戴着」。
     */
    fun step(prev: Bud, raw: Byte, charging: Boolean, chargingKnown: Boolean, nowMs: Long): Bud {
        if (raw != 0x00.toByte()) {
            return Bud(raw = raw, caseLatched = false, candidateSinceMs = null, worn = false)
        }
        if (charging || prev.caseLatched) {
            return Bud(raw = raw, caseLatched = true, candidateSinceMs = null, worn = false)
        }
        if (!chargingKnown) {
            return if (prev.worn) prev.copy(raw = raw) else Bud(raw = raw)
        }
        val since = if (prev.raw == 0x00.toByte() && prev.candidateSinceMs != null && !prev.caseLatched) {
            prev.candidateSinceMs
        } else {
            nowMs
        }
        return Bud(
            raw = raw,
            caseLatched = false,
            candidateSinceMs = since,
            worn = prev.worn || nowMs - since >= WORN_DWELL_MS,
        )
    }

    /** 充电位或电量是否已知变了。还没见过入耳包就原样返回。 */
    fun onCharging(prev: Bud, charging: Boolean, chargingKnown: Boolean, nowMs: Long): Bud {
        val raw = prev.raw ?: return prev
        return step(prev, raw, charging, chargingKnown, nowMs)
    }
}
