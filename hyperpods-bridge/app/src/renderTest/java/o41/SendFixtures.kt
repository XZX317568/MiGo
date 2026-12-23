package o41

import com.tencent.mm.replay.WechatHost

class r1(@JvmField val b: String) {
    fun a() = n1(WechatHost.messageId)
    fun c(callback: b56.l) { WechatHost.callbacks += callback }
}
class n1(@JvmField val b: Long) {
    fun a(): Boolean {
        WechatHost.requestEntries++
        if (WechatHost.throwRequest) throw IllegalStateException("synthetic request failure")
        return WechatHost.submit
    }
}
