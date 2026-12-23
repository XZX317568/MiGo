package com.tencent.mm.plugin.voipmp.platform
import com.tencent.wechat.zidl2.ZidlBaseCaller
interface c0 { fun complete() }
interface e0 { fun complete() }
object FakeApi {
    var onAction: (Int, Boolean, Boolean, Any) -> Unit = { _, _, _, _ -> }
}
class x0 : ZidlBaseCaller() {
    companion object { @JvmField val b = x0() }
    fun d(sub: Boolean, second: Boolean, callback: c0) { FakeApi.onAction(1, sub, second, callback) }
    fun f(sub: Boolean, callback: e0) { FakeApi.onAction(2, sub, false, callback) }
}
