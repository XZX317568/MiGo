package com.tencent.qqnt.kernel.nativeinterface

import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import java.util.concurrent.atomic.AtomicBoolean

interface IOperateCallback { fun onResult(code: Int, detail: String?) }
interface IKernelMsgListener {
    fun onAddSendMsg(record: MsgRecord)
    fun onMsgInfoListUpdate(records: ArrayList<MsgRecord>)
    fun onSendMsgError(msgId: Long, contact: Contact)
}
class TextElement { @JvmField var content: String = ""; fun setContent(value: String) { content = value } }
class MsgElement(@JvmField var elementType: Int, @JvmField var textElement: TextElement)
class MsgRecord(@JvmField var msgId: Long, @JvmField var chatType: Int,
                @JvmField var peerUid: String, @JvmField var sendStatus: Int)

interface IKernelMsgService {
    class CppProxy {
        @JvmField var nativeRef = 1L
        @JvmField val destroyed = AtomicBoolean(false)
        val listeners = linkedMapOf<Long, IKernelMsgListener>()
        val removed = mutableListOf<Long>()
        data class Entry(val id: Long, val contact: Contact, val elements: ArrayList<MsgElement>, val callback: IOperateCallback)
        val sends = mutableListOf<Entry>()
        var onAdd: ((IKernelMsgListener) -> Unit)? = null
        var onSend: ((Entry) -> Unit)? = null
        private var handle = 0L
        fun addKernelMsgListener(listener: IKernelMsgListener): Long {
            val id = ++handle; listeners[id] = listener; onAdd?.invoke(listener); return id
        }
        fun removeKernelMsgListener(id: Long) { removed += id; listeners.remove(id) }
        fun sendMsg(id: Long, peer: Contact, elements: ArrayList<MsgElement>, attributes: HashMap<Int, Any>, callback: IOperateCallback) {
            val entry = Entry(id, peer, elements, callback); sends += entry; onSend?.invoke(entry)
        }
    }
}
