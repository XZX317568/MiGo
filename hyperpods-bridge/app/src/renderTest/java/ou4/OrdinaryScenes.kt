package ou4

import android.os.Handler
import android.os.Looper
import java.util.LinkedList

class RequestBody(@JvmField val a: y85.a87)
class RequestEnvelope(@JvmField val a: RequestBody)

open class e0 {
    @JvmField var response: y85.b87? = null
    var originalFrameworkCallbacks = 0
    var originalNativeCallbacks = 0
    var onNativeCallback: (() -> Unit)? = null
    fun K(): y85.b87? = response
    fun onGYNetEnd(netId: Int, errType: Int, errCode: Int, message: String,
                   network: com.tencent.mm.network.v0?, data: ByteArray) {
        originalFrameworkCallbacks++
        // The real e0 runs the framework callback synchronously and posts ou4.d0 on main.
        Handler(Looper.getMainLooper()).post {
            originalNativeCallbacks++
            onNativeCallback?.invoke()
        }
    }
}

class g(action: Int, netType: Int, roomId: Int, peerId: ByteArray, capInfo: ByteArray,
        roomKey: Long, onlyAudio: Boolean, isVideoInvite: Boolean, nicList: LinkedList<*>?) : e0() {
    @JvmField val d = RequestEnvelope(RequestBody(y85.a87(roomId, action, roomKey)))
    init { response = y85.b87(roomId, roomKey) }
}
