package me.hyperpods.bridge.ui

/** App display values, not a device acknowledgement. */
internal data class EqUiSnapshot(
    val custom: Boolean = false,
    val low: Int = 50,
    val mid: Int = 50,
    val high: Int = 50,
    /**
     * 这份值是不是**真读过**服务端。
     *
     * `HpControlBus.read(EqUiSnapshot()) { … }` 在未绑定 / 调用抛异常时会原样返回这个默认值，
     * 而默认值看起来完全像一个真实状态（「推荐」打勾 + 曲线 50/50/50）——用户分不清
     * "耳机就是这个设置" 和 "我们什么都没读到"。
     *
     * 默认 **true**：这个类被直接构造出来的场合几乎都是"手里已经有真值"（测试、服务回声）；
     * 唯一会产生"假已知"的地方是 `HpControlBus.read(...)` 的兜底默认值，那一处**显式**传 false。
     */
    val known: Boolean = true,
    val confirmed: Boolean = known
) {
    fun normalized(): EqUiSnapshot = copy(
        low = low.coerceIn(0, 100),
        mid = mid.coerceIn(0, 100),
        high = high.coerceIn(0, 100)
    )
}

/** Keep a rejected optimistic service value from replacing the pre-submit App display. */
internal class EqPresentation {
    private data class Rejected(
        val session: Pair<Long, String>,
        val before: EqUiSnapshot,
        val serviceAfter: EqUiSnapshot
    )

    private var rejected: Rejected? = null

    fun show(service: EqUiSnapshot, session: Pair<Long, String>): EqUiSnapshot {
        val observed = service.normalized()
        // 没读到真值就不要再往上叠"被拒绝前的显示"：那两样都是猜的。
        if (!observed.known) return observed
        val failed = rejected ?: return observed
        if (failed.session == session && failed.serviceAfter == observed) return failed.before
        rejected = null
        return observed
    }

    fun reject(before: EqUiSnapshot, serviceAfter: EqUiSnapshot, session: Pair<Long, String>) {
        val previous = before.normalized()
        val observed = serviceAfter.normalized()
        rejected = if (previous == observed) null else Rejected(session, previous, observed)
    }

    fun accept() {
        rejected = null
    }
}
