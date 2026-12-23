package com.tencent.qqnt.kernel.api.impl

import com.tencent.qqnt.kernel.nativeinterface.*
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import com.tencent.qqnt.replay.Patched
import de.robv.android.xposed.XposedHelpers
import mqq.app.AppRuntime
import java.util.concurrent.atomic.AtomicBoolean

open class BaseService : Patched()
class sg(@JvmField val owner: AppRuntime, @JvmField val b: String, val id: String) : Patched() {
    fun c() = owner
    fun d() = id
}
class WrapperSession(val id: String = "session-a") {
    @JvmField var msg = IKernelMsgService.CppProxy()
    @JvmField var group = IKernelGroupService.CppProxy()
    fun getSessionId() = id
    fun getMsgService() = msg
    fun getGroupService() = group
}
class KernelServiceImpl(owner: AppRuntime) : Patched() {
    @JvmField var isDestroy = false
    @JvmField val isNTStartFinish = AtomicBoolean(true)
    @JvmField var wrapperSession: WrapperSession? = WrapperSession()
    @JvmField var serviceContent = sg(owner, owner.uin, wrapperSession!!.id)
    @JvmField var msg = MsgService(this)
    fun getMsgService() = msg
    fun destroy() { isDestroy = true; wrapperSession = null }
    fun onDestroy() = destroy()
    fun startSession() = Unit
}
class MsgService(val kernel: KernelServiceImpl) : BaseService() {
    data class Queued(val lambda: `MsgService$sendMsg$1`, val callback: IOperateCallback)
    val queued = mutableListOf<Queued>()
    var nextId = 700L
    var beforeNative: (() -> Unit)? = null
    fun getContent() = kernel.serviceContent
    fun getService() = kernel.wrapperSession!!.msg
    fun generateMsgUniqueId(type: Int) = ++nextId
    fun sendMsg(id: Long, peer: Contact, elements: ArrayList<MsgElement>, attributes: HashMap<Int, Any>, callback: IOperateCallback) {
        val task = XposedHelpers.newInstance(`MsgService$sendMsg$1`::class.java, this, peer, elements, attributes, id) as `MsgService$sendMsg$1`
        queued += Queued(task, callback)
    }
    fun deliver(index: Int = 0) = XposedHelpers.callMethod(queued[index].lambda, "invoke", queued[index].callback)
}
class `MsgService$generateMsgUniqueId$1` : Patched()
