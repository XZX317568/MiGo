package u21
import com.tencent.mm.replay.WechatHost
object z1 {
    @JvmField var username = "synthetic-account"
    @JvmStatic fun u() = username
}
object e2 {
    @JvmStatic fun C(peer: String): Int {
        val callback = WechatHost.beforeType
        WechatHost.beforeType = null
        callback?.invoke()
        return 1
    }
}
