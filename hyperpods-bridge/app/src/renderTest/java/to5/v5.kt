package to5

import com.tencent.mm.replay.WechatHost

class v5 {
    fun fj(peer: String, text: String, type: Int, flags: Int) {
        WechatHost.sends += WechatHost.Send(peer, text, type, flags)
        val builder = o41.r1(WechatHost.builderPeer ?: peer)
        when (WechatHost.path) {
            WechatHost.Path.DIRECT -> {
                val request = WechatHost.invoke(o41.r1::class.java, "a", builder) as o41.n1
                WechatHost.invoke(o41.n1::class.java, "a", request)
            }
            WechatHost.Path.PPC -> WechatHost.invoke(o41.r1::class.java, "c", builder, `v5$$c`(peer))
            WechatHost.Path.NONE -> Unit
            WechatHost.Path.THROW -> throw IllegalStateException("synthetic native failure")
        }
    }
}
