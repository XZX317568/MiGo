package com.tencent.qqnt.kernel.nativeinterface

import com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole
import java.util.concurrent.atomic.AtomicBoolean

/** Recording native API shape only. Authorization remains in the real candidate wrapper. */
interface IKernelGroupService {
    fun addKernelGroupListener(listener: IKernelGroupListener): Long
    fun removeKernelGroupListener(handle: Long)
    fun batchQueryCachedGroupDetailInfo(
        request: BatchQueryCachedGroupDetailInfoReq,
        callback: IBatchQueryCachedGroupDetailInfoCallback,
    )
    fun getGroupList(forceFetch: Boolean, callback: IOperateCallback)

    class CppProxy : IKernelGroupService {
        @JvmField var nativeRef: Long = 1L
        @JvmField val destroyed = AtomicBoolean(false)
        val listeners = linkedMapOf<Long, IKernelGroupListener>()
        val queries = mutableListOf<Pair<BatchQueryCachedGroupDetailInfoReq, IBatchQueryCachedGroupDetailInfoCallback>>()
        val listCallbacks = mutableListOf<IOperateCallback>()
        val listForceFetch = mutableListOf<Boolean>()
        val removed = mutableListOf<Long>()
        var listRequests = 0
            private set
        var onAdd: ((IKernelGroupListener) -> Unit)? = null
        private var nextHandle = 41L

        override fun addKernelGroupListener(listener: IKernelGroupListener): Long {
            val handle = nextHandle++
            listeners[handle] = listener
            onAdd?.invoke(listener)
            return handle
        }

        override fun removeKernelGroupListener(handle: Long) {
            removed += handle
            listeners.remove(handle)
        }

        override fun batchQueryCachedGroupDetailInfo(
            request: BatchQueryCachedGroupDetailInfoReq,
            callback: IBatchQueryCachedGroupDetailInfoCallback,
        ) {
            queries += request to callback
        }

        override fun getGroupList(forceFetch: Boolean, callback: IOperateCallback) {
            listRequests++
            listForceFetch += forceFetch
            listCallbacks += callback
        }
    }
}

interface IKernelGroupListener {
    fun onGroupDetailInfoChange(detail: GroupDetailInfo)
    fun onGroupListUpdate(type: GroupListUpdateType, groups: ArrayList<GroupSimpleInfo>)
    fun onGroupListInited(empty: Boolean)
}

interface IBatchQueryCachedGroupDetailInfoCallback {
    fun onResult(groups: ArrayList<GroupDetailInfo>)
}

class BatchQueryCachedGroupDetailInfoReq {
    @JvmField var groupCodes = arrayListOf<Long>()
}

enum class GroupStatus { KENABLE, KDISABLE, KDELETE }
enum class GroupListUpdateType { GETALL, REFRESHALL, MODIFIED, REMOVE, NOTHINGCHANGE }

class GroupDetailInfo {
    @JvmField var groupCode = 0L
    @JvmField var cmdUinPrivilege = MemberRole.MEMBER
    @JvmField var localExitGroupReason = 0
    @JvmField var shutUpAllTimestamp = 0
    @JvmField var shutUpMeTimestamp = 0
}

class GroupSimpleInfo {
    @JvmField var groupCode = 0L
    @JvmField var groupStatus = GroupStatus.KENABLE
    @JvmField var memberRole = MemberRole.MEMBER
}
